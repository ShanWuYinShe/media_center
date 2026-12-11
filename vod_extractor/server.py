import collections
import hmac
import ipaddress
import json
import os
import selectors
import shutil
import signal
import socket
import subprocess
import sys
import tempfile
import threading
import time
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse


# 整数环境变量统一解析:未设/空串回落默认值(compose 用 ${VAR:-} 注入时键存在但
# 值为空,裸 int("") 会在模块顶层炸掉进程);非数字坏值告警后回落默认值而非 crash
# loop;低于 minimum 时钳制到 minimum 并告警。全部 import 期 int 变量走这里。
def _int_env(name, default, minimum=None):
    raw = os.environ.get(name)
    if raw is None or raw == "":
        return default
    try:
        value = int(raw)
    except (TypeError, ValueError):
        print(
            f"warning: env {name}={raw!r} invalid, fallback to {default}",
            file=sys.stderr,
            flush=True,
        )
        return default
    if minimum is not None and value < minimum:
        print(
            f"warning: env {name}={raw!r} below minimum {minimum}, clamped to {minimum}",
            file=sys.stderr,
            flush=True,
        )
        return minimum
    return value


HOST = os.environ.get("HOST", "0.0.0.0")
PORT = _int_env("PORT", 8790, minimum=1)
EXTRACTOR_BIN = os.environ.get("VOD_EXTRACTOR_BIN", "yt-dlp")
# 超时派生秒数至少 1:毫秒值经 //1000 截断后为 0(如配 500ms)会让 budget 立即到期,
# max(1, ...) 保证至少给子进程 1 秒。默认值与 Dockerfile ENV 保持同值。
TIMEOUT_SECONDS = max(1, _int_env("VOD_EXTRACTOR_TIMEOUT_MS", 60000, minimum=0) // 1000)
# yt-dlp stdout 保留上限:正常格式列表 JSON 只有几十 KB(格式很多的长视频也就
# 1~2MB)。20MB 旧值在 768M 的 extractor 容器里问题不大,但 media_server 只有
# 64M,需要把单请求最坏分配压下来;两边同步收紧到 8MB,保持"extractor 超限先
# 失败"的契约(否则 server 侧会读到被截断的响应)。
MAX_OUTPUT_BYTES = _int_env("VOD_EXTRACTOR_MAX_OUTPUT_BYTES", 8 * 1024 * 1024, minimum=1)
MAX_REQUEST_BYTES = 16 * 1024
MAX_ERROR_BYTES = 64 * 1024
MAX_CONCURRENT = _int_env("VOD_EXTRACTOR_MAX_CONCURRENT", 2, minimum=1)
# 并发槽排队:满槽时不再立刻 503,先排队最多 N 毫秒(默认 3s)吸收多端
# 同时请求的短突发;等不到才返回 busy(503, reason=busy)。media_server 对
# busy 再做一次短退避重试。
# 取值上限受调用方预算约束:resolve 端到端 70s,而单次解析最长 60s,
# 若排队过久会与调用方超时相撞(客户端已放弃、槽位仍被占)。3s 下最坏
# 路径为 3s + 3s 退避 + 60s = 66s < 70s。
QUEUE_TIMEOUT_MS = _int_env("VOD_EXTRACTOR_QUEUE_TIMEOUT_MS", 3000, minimum=0)
QUEUE_TIMEOUT_SECONDS = QUEUE_TIMEOUT_MS / 1000.0
# 搜索独立超时:搜索只抓 flat 列表页(不走 Deno 签名/PO Token),典型数秒;
# 旧实现与解析共用 60s 超时,慢搜索会长时间占住并发槽,让 media_server
# (搜索超时 35s)先放弃、进程却还在跑。默认 20s 保证先于调用方结束。
SEARCH_TIMEOUT_SECONDS = max(
    1, _int_env("VOD_EXTRACTOR_SEARCH_TIMEOUT_MS", 20000, minimum=0) // 1000
)
DEFAULT_COOKIES_FILE = "/config/youtube-cookies.txt"
# extractor_command 的哨兵:区分“调用方显式传 None(本次不用 cookies)”与
# “未指定,读取全局配置”。
_USE_CONFIG_COOKIES = object()
COOKIES_FILE_ENV = os.environ.get("VOD_EXTRACTOR_COOKIES_FILE", "").strip()
COOKIES_FILE = COOKIES_FILE_ENV or DEFAULT_COOKIES_FILE
COOKIES_FILE_EXPLICIT = bool(COOKIES_FILE_ENV)
EXTRACTOR_ARGS = os.environ.get("VOD_EXTRACTOR_EXTRACTOR_ARGS", "").strip()
# 可选鉴权:非空时 /search 与 /extract 要求请求头 X-Vod-Extractor-Token 与之
# 常量时间比较相等;为空保持内网无鉴权旧行为。/health 不鉴权(探针/外部监控用)。
EXTRACTOR_TOKEN = os.environ.get("VOD_EXTRACTOR_TOKEN", "").strip()
EXTRACTOR_SEMAPHORE = threading.BoundedSemaphore(MAX_CONCURRENT)
# 并发连接数上限:ThreadingHTTPServer 每连接一线程,无上限时大量并发连接
# (即使有 30s socket 超时)也会线性堆线程。超限的新连接直接关闭——yt-dlp
# 并发只有 2,正常流量远到不了这个值,纯属资源防线。
# `or "32"` 兜住空串:compose 用 ${VAR:-} 注入时键存在但值为空,os.environ.get
# 的默认值对空串不生效,int("") 会在模块顶层炸掉进程(import 即死 → crash loop)。
MAX_CONNECTIONS = _int_env("VOD_EXTRACTOR_MAX_CONNECTIONS", 32, minimum=4)
MAX_QUERY_BYTES = 128
DEFAULT_SEARCH_LIMIT = 20
MAX_SEARCH_LIMIT = 30

# /extract 目标 host 白名单:本服务当前只服务 youtube provider(media_server 只会
# 传入 youtube watch URL),白名单把 SSRF 暴露面(含重定向后的落点之外)压到
# "youtube 域"一个出口。可用 VOD_EXTRACTOR_ALLOWED_EXTRACT_HOSTS(逗号分隔)
# 整体覆盖;留空用内置默认。
DEFAULT_ALLOWED_EXTRACT_HOSTS = (
    "youtube.com",
    "www.youtube.com",
    "youtu.be",
    "m.youtube.com",
    "music.youtube.com",
)
ALLOWED_EXTRACT_HOSTS = tuple(
    host.strip().lower().lstrip(".")
    for host in os.environ.get("VOD_EXTRACTOR_ALLOWED_EXTRACT_HOSTS", "").split(",")
    if host.strip()
) or DEFAULT_ALLOWED_EXTRACT_HOSTS

# 版本自报:GIT_VERSION 由镜像构建期写入 /app/version(仓库 git describe);
# yt-dlp 版本启动时取一次——YouTube 风控对抗依赖 yt-dlp 版本,排障必查。
try:
    with open("/app/version", encoding="utf-8") as f:
        SERVICE_VERSION = f.read().strip() or "dev"
except OSError:
    SERVICE_VERSION = "dev"

# 模块级默认值:main() 会在启动时用 global 覆盖为真实版本。此处必须存在,
# 否则任何未经 main() 的入口(如直接构造 Handler 的测试/嵌入式调用)在
# /health 上抛 NameError——而 /health 正是容器健康检查端点。
YTDLP_VERSION = "unknown"


def _ytdlp_version():
    try:
        out = subprocess.run(
            [EXTRACTOR_BIN, "--version"], capture_output=True, text=True, timeout=10
        )
        return out.stdout.strip() or "unknown"
    except Exception as error:  # 版本探测失败不影响服务
        log_internal(f"yt-dlp --version failed: {error}")
        return "unknown"


class ExtractorBusyError(RuntimeError):
    pass


class ExtractorConfigError(RuntimeError):
    """服务端自身配置错误(如显式 cookies 文件缺失/不可读)。

    必须与请求方错误(ValueError→400)区分:配置错误返回 503,
    否则排障时会把服务端问题误判为客户端请求问题。
    reason 字段随 503 响应返回给调用方分类:默认 config;
    extractor 二进制不可用时为 extractor_unavailable。调用方(media_server)
    对非空且非内容类的 reason 按基础设施故障处理,故必须带 reason,
    缺失会被误判为"该视频受限"并负缓存。
    """

    def __init__(self, message="extractor configuration error", reason="config"):
        super().__init__(message)
        self.reason = reason


class ExtractorFailedError(RuntimeError):
    """yt-dlp 非零退出的失败,带 stderr 特征分类(reason)。

    失败分类让"cookies 失效/风控拦截"(bot_check)与普通失败可区分:
    media_server 记日志、/health 汇总计数,cookies 过期从"用户报障才发现"
    变为可告警。分类依赖 yt-dlp 错误文案(撇号已兼容 U+2019),匹配不到
    回退 unknown。
    """

    def __init__(self, reason, detail=""):
        super().__init__("extractor failed")
        self.reason = reason
        self.detail = detail


# 失败计数:按分类累计 + 最近一次记录。ThreadingHTTPServer 多线程读改,
# 用锁保证计数的读改写原子;快照给 /health 时在锁内复制。
FAILURE_LOCK = threading.Lock()
FAILURE_STATS = {"total": 0, "last_reason": None, "last_at": None, "counts": {}}
# 失败滚动窗口(默认 5 分钟):进程累计计数无法判断"现在是否还在失败",
# 排障/告警需要近期速率(例如 cookies 刚失效后 bot_check 是否仍在增长)。
FAILURE_WINDOW_SECONDS = 300
FAILURE_EVENTS = collections.deque()  # (monotonic_ts, reason)

# 实时并发/成功信号:旧 /health 只有静态配置与累计失败数,无法回答
# "槽位现在是否被占满/上游是否刚恢复";这两组计数补上。
ACTIVE_LOCK = threading.Lock()
ACTIVE_STATS = {"in_flight": 0, "waiting": 0}
SUCCESS_LOCK = threading.Lock()
SUCCESS_STATS = {
    "total": 0,
    "last_at": None,
    "search_total": 0,
    "search_last_at": None,
    "extract_total": 0,
    "extract_last_at": None,
}


def _prune_failure_events_locked(cutoff):
    # 调用方必须持有 FAILURE_LOCK;从队头剪掉过期事件(deque 按时间单调入队)
    while FAILURE_EVENTS and FAILURE_EVENTS[0][0] < cutoff:
        FAILURE_EVENTS.popleft()


def record_failure(reason):
    with FAILURE_LOCK:
        FAILURE_STATS["total"] += 1
        FAILURE_STATS["last_reason"] = reason
        FAILURE_STATS["last_at"] = datetime.now(timezone.utc).isoformat()
        FAILURE_STATS["counts"][reason] = FAILURE_STATS["counts"].get(reason, 0) + 1
        FAILURE_EVENTS.append((time.monotonic(), reason))
        # 写时顺带剪枝:不能只依赖读 /health 时剪枝,否则禁用健康检查的部署
        # 下 deque 会随失败量无限增长。
        _prune_failure_events_locked(time.monotonic() - FAILURE_WINDOW_SECONDS)


def record_success(kind=None):
    """记录一次成功解析/搜索:配合 last_success_at 判断"上游是否已恢复"。

    kind 为 "search"/"extract" 时同步更新分计,供 /health 的
    search_successes/extract_successes 与总计 successes 并存展示。
    """
    with SUCCESS_LOCK:
        SUCCESS_STATS["total"] += 1
        now = datetime.now(timezone.utc).isoformat()
        SUCCESS_STATS["last_at"] = now
        if kind in ("search", "extract"):
            SUCCESS_STATS[f"{kind}_total"] = SUCCESS_STATS.get(f"{kind}_total", 0) + 1
            SUCCESS_STATS[f"{kind}_last_at"] = now


def success_snapshot():
    with SUCCESS_LOCK:
        return dict(SUCCESS_STATS)


def active_snapshot():
    with ACTIVE_LOCK:
        return dict(ACTIVE_STATS)


def failure_window_snapshot(window_seconds=FAILURE_WINDOW_SECONDS):
    cutoff = time.monotonic() - window_seconds
    with FAILURE_LOCK:
        _prune_failure_events_locked(cutoff)
        counts = {}
        for _, reason in FAILURE_EVENTS:
            counts[reason] = counts.get(reason, 0) + 1
    return {"window_seconds": window_seconds, "total": sum(counts.values()), "counts": counts}


def failure_snapshot():
    with FAILURE_LOCK:
        return {
            "total": FAILURE_STATS["total"],
            "counts": dict(FAILURE_STATS["counts"]),
            "last_reason": FAILURE_STATS["last_reason"],
            "last_at": FAILURE_STATS["last_at"],
        }


# 错误文案里的撇号可能是 ASCII(')也可能是 Unicode 右单引号(’,U+2019)。
# yt-dlp 实测输出的是后者,只匹配 ASCII 会让真实的风控文案落进 unknown——
# 而 bot_check 正是 cookies 失效告警的唯一信号(见 README 监控章节)。
_PUNCT_NORMALIZE = str.maketrans(
    {"\u2019": "'", "\u2018": "'", "\u02bc": "'", "\u02b9": "'"}
)


def classify_failure(stderr_text):
    """按 stderr 特征给 yt-dlp 失败归类(小写匹配,容忍文案前后缀变化)。

    分类依据是 YouTube/yt-dlp 的真实错误文案;上游改文案时分类会退回
    unknown,不影响服务可用性。匹配前先把 Unicode 撇号折叠成 ASCII,
    避免因排版符号差异漏判(实测 yt-dlp 用的是 U+2019)。
    """
    low = (stderr_text or "").translate(_PUNCT_NORMALIZE).lower()
    if "confirm you're not a bot" in low:
        return "bot_check"
    if "http error 429" in low or "too many requests" in low:
        return "rate_limited"
    if "video unavailable" in low or "has been removed" in low or "private video" in low:
        return "unavailable"
    if (
        "not available in your country" in low
        or "geo-restricted" in low
        or "geo-blocked" in low
        or "blocked it in your country" in low
    ):
        return "geo_blocked"
    return "unknown"


class RequestBodyTimeoutError(OSError):
    """读取请求体超时/中断(客户端慢发或中途断开)。

    与上游 yt-dlp 超时共用 TimeoutError 名称但语义相反:前者是请求方的
    问题(408),后者才是 extractor timed out(504)。继承 OSError 而非
    TimeoutError,避免被 do_POST 的 `except TimeoutError` 抢先捕获。
    """


class Handler(BaseHTTPRequestHandler):
    server_version = "vod-extractor/1.0"
    # HTTP/1.1 + 每个响应都带 content-length(send_json 保证):media_server 的
    # http.Client 连接池可以复用 TCP,不必每次调用新建连接。BaseHTTPRequestHandler
    # 默认 HTTP/1.0(响应后关连接)。
    protocol_version = "HTTP/1.1"
    # socket 级读超时:慢速连接(慢发请求头/体)不能无限占用线程,
    # 内网暴露也保留这道防线。
    timeout = 30

    def do_GET(self):
        self.started_at = time.monotonic()
        if urlparse(self.path).path == "/health":
            successes = success_snapshot()
            self.send_json(
                200,
                {
                    "ok": True,
                    "version": SERVICE_VERSION,
                    "ytdlp": YTDLP_VERSION,
                    # cookies 健康信号:cookies 过期/缺失会让 YouTube 解析全部失败
                    # (/search 走 flat 列表页不受影响),且不产生主动告警,外部监控靠
                    # 此字段告警(见 README)。
                    "cookies": cookies_health(),
                    # 失败计数(按分类累计):bot_check 持续增长 = cookies 失效/风控
                    # 拦截,外部监控据此告警(见 README 监控章节),不必等用户报障。
                    "failures": failure_snapshot(),
                    # 近 5 分钟失败速率:进程累计计数看不出"现在是否还在失败"
                    # (cookies 刚修好后 bot_check 是否停止增长)。
                    "failures_window": failure_window_snapshot(),
                    # 实时并发:waiting>0 说明槽位满在排队,in_flight 显示当前占用。
                    "active": active_snapshot(),
                    # 成功信号:last_at 可用于判断上游是否刚恢复(cookies/PO Token)。
                    "successes": successes,
                    # 分计:搜索成功不能掩盖解析仍在失败(或反之),两个端点各看各的。
                    "search_successes": {
                        "total": successes.get("search_total", 0),
                        "last_at": successes.get("search_last_at"),
                    },
                    "extract_successes": {
                        "total": successes.get("extract_total", 0),
                        "last_at": successes.get("extract_last_at"),
                    },
                    # 并发/超时配置:排查"第三台电视 503"时先看这里——
                    # 槽位满 + 排队超时才是 busy,不是视频问题。
                    "concurrency": {
                        "max": MAX_CONCURRENT,
                        "queue_timeout_ms": QUEUE_TIMEOUT_MS,
                        "extract_timeout_ms": TIMEOUT_SECONDS * 1000,
                        "search_timeout_ms": SEARCH_TIMEOUT_SECONDS * 1000,
                    },
                },
            )
            return
        # 未知路径:请求体未读,连接上剩余字节会污染 keep-alive 下一个请求,关连接
        self.close_connection = True
        self.send_json(404, {"error": "not found"})

    def do_POST(self):
        self.started_at = time.monotonic()
        route_path = urlparse(self.path).path
        if route_path not in {"/extract", "/search"}:
            # 未知路径不读请求体:直接关连接,避免剩余 body 被当作下一请求行解析
            self.close_connection = True
            self.send_json(404, {"error": "not found"})
            return
        if not self._is_authorized():
            # 鉴权在读 body 前拦截:body 未读,关连接防 keep-alive 错位
            self.close_connection = True
            self.send_json(401, {"error": "unauthorized"})
            return

        try:
            payload = self.read_json_body()
            if route_path == "/extract":
                url = payload.get("url")
                if not isinstance(url, str) or not is_http_url(url):
                    self.send_json(400, {"error": "url must be an http(s) URL"})
                    return
                if not is_safe_target(url):
                    self.send_json(400, {"error": "url target is not allowed"})
                    return
                if not is_allowed_extract_host(urlparse(url).hostname):
                    self.send_json(400, {"error": "url host is not allowed"})
                    return
                extracted = extract_vod(url)
            else:
                query, limit = parse_search_payload(payload)
                extracted = search_youtube(query, limit)
        except TimeoutError:
            # 带 reason=timeout:调用方据此按基础设施故障处理(缺失会被误分类为视频受限)
            self.send_json(504, {"error": "extractor timed out", "reason": "timeout"})
            return
        except RequestBodyTimeoutError as error:
            # 客户端慢发 body 撞上 socket 读超时:408 语义精确,不与上游超时
            # (504)混用,保住"504 率 = extractor 超时"的监控语义。
            # body 只读到一半,连接状态已不可信,发完响应即关闭。
            self.close_connection = True
            self.send_json(408, {"error": str(error)})
            return
        except ValueError as error:
            self.send_json(400, {"error": str(error)})
            return
        except ExtractorBusyError as error:
            # reason=busy:media_server 据此判定"可重试的容量问题",做一次短
            # 退避重试并映射成 503 SERVICE_BUSY(而不是误导性的 502 视频受限)。
            self.send_json(503, {"error": str(error), "reason": "busy"})
            return
        except ExtractorConfigError as error:
            # 服务端配置问题(如 cookies 不可用)是 503,不是客户端的 400;
            # 带 reason 供调用方区分 config/extractor_unavailable 等基础设施故障
            self.send_json(503, {"error": str(error), "reason": error.reason})
            return
        except ExtractorFailedError as error:
            # 502 body 带 reason 分类(bot_check/rate_limited/...):media_server
            # 记日志用,普通 RuntimeError 的 502 无 reason(兼容旧客户端只读 error)。
            self.send_json(502, {"error": str(error), "reason": error.reason})
            return
        except RuntimeError as error:
            self.send_json(502, {"error": str(error)})
            return
        except Exception as error:  # 兜底:不让 handler 崩溃成空响应
            log_internal(f"unhandled error: {error}")
            self.send_json(500, {"error": "internal error"})
            return

        record_success("extract" if route_path == "/extract" else "search")
        self.send_json(200, extracted)

    def _is_authorized(self):
        # 未配置 token 时保持内网无鉴权旧行为;比较用 bytes 避免非 ASCII 头触发
        # hmac.compare_digest 对 str 的 ASCII 限制抛 TypeError。
        if not EXTRACTOR_TOKEN:
            return True
        provided = self.headers.get("X-Vod-Extractor-Token", "")
        if not isinstance(provided, str):
            return False
        return hmac.compare_digest(
            provided.encode("utf-8"), EXTRACTOR_TOKEN.encode("utf-8")
        )

    def read_json_body(self):
        try:
            length = int(self.headers.get("content-length", "0"))
        except ValueError:
            # content-length 非数字:int() 的英文异常文案不回给客户端,统一标准 400。
            raise ValueError("request body is required") from None
        if length <= 0:
            raise ValueError("request body is required")
        if length > MAX_REQUEST_BYTES:
            # 超限 body 不读完直接拒绝:剩余字节会污染 keep-alive 的下一请求,
            # 置关连接而不是尝试排空未知长度的剩余体。
            self.close_connection = True
            raise ValueError("request body is too large")
        try:
            raw = self.rfile.read(length)
        except OSError as error:
            # 客户端慢发/中断 body 撞上 socket 读超时(Handler.timeout):
            # socket.timeout 即 TimeoutError,不拦截会落到 do_POST 的
            # `except TimeoutError → 504`,与上游 yt-dlp 超时混为一谈。
            raise RequestBodyTimeoutError("request body read failed") from error
        try:
            payload = json.loads(raw)
        except json.JSONDecodeError as error:
            raise ValueError("request body must be JSON") from error
        if not isinstance(payload, dict):
            raise ValueError("request body must be a JSON object")
        return payload

    def send_json(self, status, payload):
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        try:
            self.send_response(status)
            self.send_header("content-type", "application/json; charset=utf-8")
            self.send_header("content-length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
        except (BrokenPipeError, ConnectionResetError, TimeoutError):
            # 客户端已断连(调用方超时主动放弃很常见)或慢客户端写响应撞上 socket
            # 写超时(Handler.timeout,socket.timeout 即 TimeoutError):关闭连接并
            # 吞掉异常,否则漏到 ThreadingMixIn.handle_error 打整段 traceback;
            # 访问日志照记(status 是真实产生的)。
            self.close_connection = True
        self.log_json(status, payload)

    def log_json(self, status, payload):
        path = urlparse(self.path).path
        if path == "/health" and status < 400:
            return
        started_at = getattr(self, "started_at", time.monotonic())
        entry = {
            "ts": datetime.now(timezone.utc).isoformat(),
            "level": "error" if status >= 500 else "warn" if status >= 400 else "info",
            "client": self.client_address[0],
            "method": self.command,
            "path": path,
            "status": status,
            "duration_ms": round((time.monotonic() - started_at) * 1000, 3),
        }
        error = payload.get("error") if isinstance(payload, dict) else None
        if error:
            entry["error"] = str(error)[:2000]
        print(json.dumps(entry, ensure_ascii=False), file=sys.stdout, flush=True)

    def log_request(self, code="-", size="-"):
        return

    def log_message(self, format, *args):
        return

    def version_string(self):
        # 收敛指纹:不回显 Python 小版本号(默认实现含 sys_version)。
        return self.server_version

    def send_error(self, code, message=None, explain=None):
        # 框架层错误(400 请求行语法错误、501 未实现方法、431 头超限等)统一
        # 返回 JSON,且不回显 message 中的攻击者可控片段(默认实现会把坏请求行
        # 原样嵌进 HTML 错误页)。
        errors = {
            400: "bad request",
            401: "unauthorized",
            404: "not found",
            408: "request timeout",
            431: "request header fields too large",
            500: "internal error",
            501: "not implemented",
        }
        self.send_json(code, {"error": errors.get(code, "error")})


def is_http_url(value):
    parsed = urlparse(value)
    return parsed.scheme in {"http", "https"} and bool(parsed.netloc)


def is_safe_target(value):
    """SSRF 防护:拒绝解析到私有/环回/链路本地/保留网段的目标。

    yt-dlp 会以容器身份访问该 URL,若不限制,攻击者可让它打云元数据端点
    (169.254.169.254)、Docker 内网网关、同 compose 网络的 admin 接口。

    判定策略:
    - 字面 IP:直接校验,私网/环回/链路本地/保留/组播/未指定一律拒绝。
    - 域名:解析全部 A/AAAA 记录,**任一地址命中私网/保留即拒绝**;
      DNS 失败或无可用解析结果 fail-closed 拒绝(旧"任一公网即放行/DNS 失败
      放行"会让 yt-dlp 二次解析落到私网记录,混合记录正是重绑定攻击形态)。
    注意:DNS 与实际请求之间仍有 TOCTOU 窗口,无法在应用层完全消除;
    /extract 的 host 白名单是第二道防线。
    """
    parsed = urlparse(value)
    host = parsed.hostname
    if not host:
        return False
    # 先按字面 IP 校验(域名可能是 IP 字面量)
    try:
        ip = ipaddress.ip_address(host)
    except ValueError:
        # 域名:全部解析地址都必须为非私网/保留地址才放行
        try:
            infos = socket.getaddrinfo(host, None)
        except socket.gaierror:
            return False
        has_any_address = False
        for info in infos:
            try:
                ip = ipaddress.ip_address(info[4][0])
            except (ValueError, IndexError):
                continue
            has_any_address = True
            if _is_private_or_reserved(ip):
                return False
        # 无任何可解析地址(含空结果/畸形记录)→ fail-closed
        return has_any_address
    return not _is_private_or_reserved(ip)


# CGNAT 共享地址段 100.64.0.0/10:Python ipaddress 不将其标为 is_private,
# 但云厂商元数据/内网常驻该段(如 100.100.100.200),必须显式拒绝。
_CGNAT_NETWORK = ipaddress.ip_network("100.64.0.0/10")


def _is_private_or_reserved(ip):
    return (
        ip.is_private
        or ip.is_loopback
        or ip.is_link_local
        or ip.is_reserved
        or ip.is_multicast
        or ip.is_unspecified
        or (ip.version == 4 and ip in _CGNAT_NETWORK)
    )


def is_allowed_extract_host(host):
    """host 白名单判定:与允许项相等或为其子域(大小写/末尾点归一化)。

    host 取自 urlparse().hostname(已剥端口与 user:pass);YouTube 各区域
    前缀(www./m./music.)靠子域规则覆盖。
    """
    host = (host or "").strip().lower().rstrip(".")
    if not host:
        return False
    for allowed in ALLOWED_EXTRACT_HOSTS:
        if host == allowed or host.endswith("." + allowed):
            return True
    return False


def acquire_extractor_slot():
    """获取一个 yt-dlp 并发槽:满槽时先排队 QUEUE_TIMEOUT_SECONDS,超时才 busy。

    同步维护 /health 的 active 计数(waiting=排队中,in_flight=已占槽),
    排障时能直接区分"第三台电视 503 是槽位满还是排队超时"。
    """
    with ACTIVE_LOCK:
        ACTIVE_STATS["waiting"] += 1
    try:
        if QUEUE_TIMEOUT_SECONDS > 0:
            acquired = EXTRACTOR_SEMAPHORE.acquire(timeout=QUEUE_TIMEOUT_SECONDS)
        else:
            acquired = EXTRACTOR_SEMAPHORE.acquire(blocking=False)
    finally:
        with ACTIVE_LOCK:
            if ACTIVE_STATS["waiting"] > 0:
                ACTIVE_STATS["waiting"] -= 1
    if not acquired:
        raise ExtractorBusyError("extractor is busy")
    with ACTIVE_LOCK:
        ACTIVE_STATS["in_flight"] += 1


def release_extractor_slot():
    with ACTIVE_LOCK:
        if ACTIVE_STATS["in_flight"] > 0:
            ACTIVE_STATS["in_flight"] -= 1
    EXTRACTOR_SEMAPHORE.release()


def extract_vod(url):
    acquire_extractor_slot()
    try:
        return run_extractor(url, single_video=True)
    finally:
        release_extractor_slot()


def parse_search_payload(payload):
    """校验 /search 请求体,返回 (query, limit)。非法时抛 ValueError(→400)。"""
    query = payload.get("query")
    if not isinstance(query, str) or not query.strip():
        raise ValueError("query is required")
    query = query.strip()
    if len(query.encode("utf-8")) > MAX_QUERY_BYTES:
        raise ValueError("query is too long")
    limit = payload.get("limit", DEFAULT_SEARCH_LIMIT)
    if isinstance(limit, bool) or not isinstance(limit, int) or limit < 1 or limit > MAX_SEARCH_LIMIT:
        raise ValueError(f"limit must be an integer in [1, {MAX_SEARCH_LIMIT}]")
    return query, limit


def search_youtube(query, limit):
    """YouTube 搜索:走 yt-dlp 的 ytsearch 伪播放列表(--flat-playlist 只抓
    搜索结果页,不逐个解析视频),与观众浏览器同一条公开前端路径,无 Data API 配额。
    flat 列表页不触发播放风控,不带 cookies。"""
    acquire_extractor_slot()
    try:
        return run_extractor(
            f"ytsearch{limit}:{query}",
            single_video=False,
            timeout_seconds=SEARCH_TIMEOUT_SECONDS,
            need_cookies=False,
        )
    finally:
        release_extractor_slot()


def run_extractor(url, single_video=True, timeout_seconds=None, need_cookies=True):
    # cookies 源文件在部署时是只读挂载:yt-dlp 退出时会回写 cookies,
    # 直接 --cookies /config/youtube-cookies.txt 会抛
    # "Read-only file system",把成功解析变成 502。每次执行复制到容器内
    # 可写的临时文件(0600),结束后删除。
    # need_cookies=False(搜索)跳过复制:ytsearch flat 列表页不需要 cookies,
    # 也免去了每次搜索一次文件复制,更不会让 cookies 配置错误连带拖垮搜索。
    cookies_file = writable_cookies_copy() if need_cookies else None
    try:
        return _run_extractor(url, single_video, cookies_file, timeout_seconds)
    finally:
        if cookies_file:
            try:
                os.unlink(cookies_file)
            except OSError:
                pass


def _run_extractor(url, single_video, cookies_file, timeout_seconds=None):
    # start_new_session=True 让 yt-dlp 及其子进程(ffmpeg 等)独占进程组,
    # stop_process 用 os.killpg 杀整组,避免 SIGKILL 只杀主进程留下孤儿。
    try:
        process = subprocess.Popen(
            extractor_command(url, single_video, cookies_file=cookies_file),
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            start_new_session=True,
        )
    except OSError as error:
        # 二进制缺失/不可执行是服务自身配置问题(503),不是请求方错误;
        # 带 reason 且计数进失败统计,供 /health 与调用方告警分类。
        record_failure("extractor_unavailable")
        raise ExtractorConfigError(
            "extractor unavailable", reason="extractor_unavailable"
        ) from error
    try:
        stdout, stderr = read_limited_process_output(process, timeout_seconds)
    except TimeoutError:
        record_failure("timeout")
        raise
    except RuntimeError as error:
        # read_limited_process_output 的 RuntimeError 只有"输出超上限"一种;
        # 转成带 reason 的 ExtractorFailedError 走 502+(reason),不再以裸 RuntimeError
        # 丢失分类被调用方误判为内容类失败。
        record_failure("output_too_large")
        raise ExtractorFailedError("output_too_large", "extractor output is too large") from error
    if process.returncode != 0:
        # 分类必须看完整 stderr(已截断在 64KB 内):先截断再分类会把后置的
        # ERROR 行(如 bot_check)漏进 unknown,日志与异常 detail 再截 2000。
        detail = stderr.decode("utf-8", errors="replace").strip()
        if detail:
            log_internal(f"yt-dlp exited {process.returncode}: {detail[:2000]}")
        reason = classify_failure(detail)
        record_failure(reason)
        raise ExtractorFailedError(reason, detail[:2000])

    try:
        return json.loads(stdout)
    except json.JSONDecodeError as error:
        record_failure("invalid_json")
        raise ExtractorFailedError(
            "invalid_json", "extractor returned invalid JSON"
        ) from error


def log_internal(message):
    entry = {
        "ts": datetime.now(timezone.utc).isoformat(),
        "level": "error",
        "msg": str(message)[:2000],
    }
    print(json.dumps(entry, ensure_ascii=False), file=sys.stdout, flush=True)


def extractor_command(target, single_video=True, cookies_file=_USE_CONFIG_COOKIES):
    command = [EXTRACTOR_BIN, "--dump-single-json", "--no-warnings"]
    if single_video:
        command.append("--no-playlist")
    else:
        # 搜索结果是一个"播放列表":flat 模式只抓列表页(快),绝不逐个解析视频。
        command.append("--flat-playlist")
    if EXTRACTOR_ARGS:
        # yt-dlp 单个 --extractor-args 只能承载一个 extractor 命名空间:
        # 多个命名空间拼进同一个 flag 时,后面的段会被嵌进第一个
        # extractor 的参数字典而失效。故按 ";" 拆分,每段生成一个独立
        # flag(保持顺序;空段/纯空白段跳过)。单段时与拆分前完全一致。
        for extractor_arg in EXTRACTOR_ARGS.split(";"):
            extractor_arg = extractor_arg.strip()
            if extractor_arg:
                command.extend(["--extractor-args", extractor_arg])
    if cookies_file is _USE_CONFIG_COOKIES:
        cookies_file = extractor_cookies_file()
    if cookies_file:
        command.extend(["--cookies", cookies_file])
    command.append(target)
    return command


def writable_cookies_copy():
    """把只读 cookies 源复制到容器内可写临时文件,供 yt-dlp 回写。"""
    source = extractor_cookies_file()
    if not source:
        return None
    fd, path = tempfile.mkstemp(prefix="vod-extractor-cookies-", suffix=".txt")
    try:
        with os.fdopen(fd, "wb") as dst, open(source, "rb") as src:
            shutil.copyfileobj(src, dst)
        os.chmod(path, 0o600)
        return path
    except OSError as error:
        # 源文件在 extractor_cookies_file 检查后被删/不可读等运行期变化:
        # 归为配置错误(503)而非未捕获的 500。
        try:
            os.close(fd)
        except OSError:
            pass
        try:
            os.unlink(path)
        except OSError:
            pass
        raise ExtractorConfigError(
            "configured cookies file is missing or not readable"
        ) from error
    except BaseException:
        try:
            os.close(fd)
        except OSError:
            pass
        try:
            os.unlink(path)
        except OSError:
            pass
        raise


def extractor_cookies_file():
    if not COOKIES_FILE:
        return None
    if os.path.isfile(COOKIES_FILE) and os.access(COOKIES_FILE, os.R_OK):
        return COOKIES_FILE
    if COOKIES_FILE_EXPLICIT:
        # 存在但不可读(宿主属主 0600 直挂)与缺失同样致命,统一走配置错误(503)
        raise ExtractorConfigError("configured cookies file is missing or not readable")
    return None


def cookies_health():
    """/health 暴露的 cookies 文件健康信号(只读元数据,不含内容)。

    cookies 过期/缺失时解析与搜索全部失败但不产生主动告警,外部监控
    依赖本字段:present=false 或 age_seconds 异常增大即应告警。
    """
    if not COOKIES_FILE:
        return {"configured": False}
    try:
        stat = os.stat(COOKIES_FILE)
    except OSError:
        return {"configured": COOKIES_FILE_EXPLICIT, "present": False}
    return {
        "configured": COOKIES_FILE_EXPLICIT,
        "present": True,
        "readable": os.access(COOKIES_FILE, os.R_OK),
        "age_seconds": max(0, int(time.time() - stat.st_mtime)),
    }


def read_limited_process_output(process, timeout_seconds=None):
    selector = selectors.DefaultSelector()
    stdout = bytearray()
    stderr = bytearray()
    # 搜索走独立的更短超时(SEARCH_TIMEOUT_SECONDS);解析用全局 TIMEOUT_SECONDS
    # (解析含 Deno 签名/PO Token,冷启动 25~30s)。
    budget = TIMEOUT_SECONDS if timeout_seconds is None else timeout_seconds
    deadline = time.monotonic() + budget

    for name, stream in (("stdout", process.stdout), ("stderr", process.stderr)):
        if stream is None:
            continue
        os.set_blocking(stream.fileno(), False)
        selector.register(stream, selectors.EVENT_READ, name)

    try:
        while selector.get_map():
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                stop_process(process)
                raise TimeoutError("extractor timed out")
            for key, _ in selector.select(remaining):
                stream = key.fileobj
                name = key.data
                try:
                    chunk = stream.read1(65536)
                except BlockingIOError:
                    continue
                if chunk is None:
                    continue
                if chunk == b"":
                    selector.unregister(stream)
                    continue
                if name == "stdout":
                    if len(stdout) + len(chunk) > MAX_OUTPUT_BYTES:
                        stop_process(process)
                        raise RuntimeError("extractor output is too large")
                    stdout.extend(chunk)
                else:
                    remaining_error = MAX_ERROR_BYTES - len(stderr)
                    if remaining_error > 0:
                        stderr.extend(chunk[:remaining_error])
        try:
            process.wait(timeout=1)
        except subprocess.TimeoutExpired as error:
            stop_process(process)
            raise TimeoutError("extractor timed out") from error
        return bytes(stdout), bytes(stderr)
    finally:
        selector.close()
        # 显式关闭 pipe fd,不依赖 Popen GC(异常路径下可能滞后回收)
        for stream in (process.stdout, process.stderr):
            if stream is not None:
                try:
                    stream.close()
                except OSError:
                    pass


def stop_process(process):
    # 杀整个进程组(start_new_session=True 创建的),收掉 yt-dlp 派生的 ffmpeg
    # 等子进程,避免孤儿继续消耗资源。先取 pgid 再判活:进程刚退出被回收时
    # getpgid 抛 ProcessLookupError 直接跳过杀;僵尸子进程 pgid 仍可取到、
    # poll() 会回收它并返回退出码而不再误杀。进程组失效时退回杀单个进程。
    try:
        pgid = os.getpgid(process.pid)
    except (ProcessLookupError, PermissionError):
        pgid = None
    if pgid is not None:
        if process.poll() is None:
            try:
                os.killpg(pgid, signal.SIGKILL)
            except (ProcessLookupError, PermissionError):
                process.kill()
    elif process.poll() is None:
        process.kill()
    try:
        process.wait(timeout=5)
    except subprocess.TimeoutExpired:
        log_internal(f"process {process.pid} did not exit after kill")


class BoundedThreadingHTTPServer(ThreadingHTTPServer):
    """并发连接数有上限的 ThreadingHTTPServer。

    超限的新连接在 process_request 阶段直接关闭(不发响应,客户端表现为连接
    被重置);已接入的连接不受影响。槽位在连接处理线程结束时释放。
    """

    def __init__(self, *args, **kwargs):
        super().__init__(*args, **kwargs)
        self._conn_slots = threading.BoundedSemaphore(MAX_CONNECTIONS)

    def process_request(self, request, client_address):
        if not self._conn_slots.acquire(blocking=False):
            self.close_request(request)
            return
        try:
            super().process_request(request, client_address)
        except (RuntimeError, OSError):
            # 线程起不来(资源耗尽下 Thread.start 抛 "can't start new thread"):
            # 已拿到的槽位必须归还,否则每次失败都永久少一个名额,最终所有新连接
            # 都被当成超限关闭。
            self._conn_slots.release()
            self.close_request(request)

    def process_request_thread(self, request, client_address):
        try:
            super().process_request_thread(request, client_address)
        finally:
            self._conn_slots.release()

    def handle_error(self, request, client_address):
        # 读请求行/头阶段发生在 handler 的 try 块之外,客户端断连或慢速
        # (socket 超时)会直接漏到这里打整段 traceback;这类属常见噪音,
        # 静默即可,其余异常仍走默认输出(保留真 bug 的现场)。
        error = sys.exc_info()[1]
        if isinstance(error, (BrokenPipeError, ConnectionResetError, TimeoutError)):
            return
        super().handle_error(request, client_address)


def main():
    global YTDLP_VERSION
    YTDLP_VERSION = _ytdlp_version()
    # 启动期校验:显式配置的 cookies 文件必须存在且可读,否则 fail-fast
    # (避免运行期每次请求都报错,且静默降级会让登录受限内容解析全失败)。
    if COOKIES_FILE_EXPLICIT and not (
        os.path.isfile(COOKIES_FILE) and os.access(COOKIES_FILE, os.R_OK)
    ):
        print(
            f"error: configured cookies file missing or not readable: {COOKIES_FILE}",
            file=sys.stderr,
        )
        sys.exit(1)

    server = BoundedThreadingHTTPServer((HOST, PORT), Handler)
    server.daemon_threads = True
    print(f"vod extractor {SERVICE_VERSION} (yt-dlp {YTDLP_VERSION}) listening on {HOST}:{PORT}", flush=True)
    server.serve_forever()


if __name__ == "__main__":
    main()
