# VOD Extractor

Internal HTTP wrapper around `yt-dlp` for resolving public VOD playback metadata.

`media_server` calls `POST /extract` on the internal Docker network (via `GET /api/v1/providers/youtube/resolve`, see `media_server/youtube.go`) when resolving YouTube playback URLs for the app. Keeping `yt-dlp` here avoids shipping Python and extractor dependencies in the main media API image.

**Deployment requirement**: YouTube serves bot-check failures ("Sign in to confirm you're not a bot") to datacenter IPs on every player client, so server deployments MUST provide a YouTube cookies file for **playback extraction** (see `VOD_EXTRACTOR_COOKIES_FILE` below). Without cookies, every `/extract` call fails regardless of `VOD_EXTRACTOR_EXTRACTOR_ARGS`. Search (`/search`) is **not** affected: yt-dlp's flat `ytsearch` listing page does not trigger the bot check, so search keeps working without cookies (verified in production 2026-10-12).

Current YouTube playback extraction additionally requires (verified 2026-11-01):
- **Deno + `yt-dlp-ejs`** to solve signature/n challenges (baked into the image);
- **`bgutil-ytdlp-pot-provider` plugin + a reachable provider** (compose runs `bgutil_pot`);
- **≥768M memory** (256M gets OOM-killed while Deno solves challenges).

Missing any of them yields "no formats" / "The page needs to be reloaded", not a bot-check. Cookies are mounted read-only; the service copies them to a writable temp file per **extraction** because yt-dlp writes cookies back on exit (`/search` runs without `--cookies` at all, see API below).

## API

- `GET /health`
- `POST /extract` with JSON body `{ "url": "https://..." }`
- `POST /search` with JSON body `{ "query": "...", "limit": 20 }` — YouTube search via
  yt-dlp `ytsearch{N}` with `--flat-playlist` (search results page only, no per-video
  extraction). Shares the Data-API-free public frontend path with regular viewers, so
  there is no quota; costs a few seconds per call. Unlike /extract, it does **not**
  require cookies: the flat search-results page is not subject to the bot check
  (verified in production 2026-10-12 — search succeeded with no cookies present),
  so the service never passes `--cookies` for search and a broken cookies file cannot
  take search down. Response is the raw yt-dlp playlist JSON (`entries[]`).

## Runtime limits

Numeric limit variables (`*_TIMEOUT_MS`, `*_MAX_OUTPUT_BYTES`, `*_MAX_CONCURRENT`, `*_MAX_CONNECTIONS`) fall back to their defaults when unset **or empty**: compose `${VAR:-}` injection can produce an empty string, and `int("")` at import time would crash-loop the container.

- `VOD_EXTRACTOR_TIMEOUT_MS` caps each `/extract` yt-dlp run (default 60000, same as the image ENV; the budget covers Deno signature solving).
- `VOD_EXTRACTOR_SEARCH_TIMEOUT_MS` caps each `/search` yt-dlp run (default 20000). Search never runs the Deno/PO-Token path, so giving it the same long budget as extraction only keeps a concurrency slot occupied after the caller has already given up.
- `VOD_EXTRACTOR_MAX_OUTPUT_BYTES` caps stdout retained from yt-dlp (default 8 MiB, aligned with media_server's extractor-response read limit; the extractor fails first instead of media_server receiving a truncated JSON).
- `VOD_EXTRACTOR_MAX_CONCURRENT` caps concurrent yt-dlp processes (default 2).
- `VOD_EXTRACTOR_TOKEN` optionally requires the `X-Vod-Extractor-Token` header on `/search` and `/extract` (constant-time comparison; missing/wrong token gets `401`). Empty (default) keeps the internal-network no-auth behavior; `GET /health` is never authenticated. Set it together on extractor and media_server when enabling.
- `VOD_EXTRACTOR_QUEUE_TIMEOUT_MS` sets how long a request waits for a free concurrency slot before failing with `503 {"error": "extractor is busy", "reason": "busy"}` (default 3000; `0` restores immediate rejection). Waiting absorbs short multi-client bursts: media_server retries `reason=busy` once with a short backoff and maps a persistent busy to `503 SERVICE_BUSY` + `Retry-After` (instead of a misleading "video restricted" 502). Because the wait has to fit the caller's budget, the default keeps queue + run times under media_server's search (35s) and resolve (70s) timeouts.
- `VOD_EXTRACTOR_EXTRACTOR_ARGS` optionally passes `--extractor-args` values to yt-dlp without using a shell. Separate multiple extractor namespaces with `;`: the server splits the value on `;` and emits one `--extractor-args` flag per non-empty segment, in order (a single segment emits exactly one flag, as before; empty/whitespace-only segments are skipped). A single flag can only carry one namespace — extra segments packed into one flag are nested into the first extractor and ignored. The compose default is only `youtubepot-bgutilhttp:base_url=http://bgutil_pot:4416`; keep the `youtubepot-bgutilhttp` entry **first** when overriding; otherwise the plugin falls back to 127.0.0.1 and only low formats are returned.
- `VOD_EXTRACTOR_COOKIES_FILE` optionally points to a Netscape cookies file for yt-dlp. In the `deploy/` compose deployment, place YouTube cookies at `deploy/data/vod/youtube-cookies.txt`; the container mounts that directory read-only at `/config`, and `/config/youtube-cookies.txt` is used automatically when the file exists. If `VOD_EXTRACTOR_COOKIES_FILE` is set explicitly, the file must exist and be readable (otherwise requests fail with 503). `GET /health` exposes a `cookies` object (`configured`/`present`/`readable`/`age_seconds`) for expiry alerting.
- `GET /health` also exposes a `concurrency` object (`max` / `queue_timeout_ms` / `extract_timeout_ms` / `search_timeout_ms`) so operators can tell "slot queue timed out" apart from a video/cookie problem.
- `GET /health` also exposes live counters: `active` (`in_flight` / `waiting`) for current slot usage (waiting > 0 means callers are queued), `successes` (`total` / `last_at`) to confirm extraction just recovered, and `failures_window` (last 5 minutes: `window_seconds` / `total` / `counts`) so monitoring can alert on the current failure rate instead of the process-lifetime total.
- `GET /health` also exposes a `failures` object (`total`/`counts`/`last_reason`/`last_at`): yt-dlp failures are classified by stderr signatures (`bot_check` = cookies expired / bot check, `rate_limited`, `unavailable`, `geo_blocked`, `timeout`, ...). A rising `bot_check` count with a fresh cookies file means the session itself has expired — replace the cookies file; error bodies carry the same `reason` field for callers to log: extractor failures carry `reason` on the appropriate status (`502` for `bot_check`/`rate_limited`/`unavailable`/`geo_blocked`/`output_too_large`/`invalid_json`, `504` with `reason=timeout` for timeouts; configuration problems are `503` with `reason=config`, and a missing/unexecutable yt-dlp binary is `503` with `reason=extractor_unavailable`). Callers must treat a present non-content `reason` as an infrastructure failure.  For alerting prefer `failures_window.counts` (current 5-minute rate): the cumulative `failures.total` never decreases and therefore cannot tell "still broken" from "already recovered".
- yt-dlp staleness alerting: yt-dlp is pinned via `deploy/versions.env` and YouTube can break an old build without notice (bot-check/no-formats failures). External monitoring should compare the `ytdlp` field of `GET /health` against `YT_DLP_VERSION` in `deploy/versions.env` and alert once the deployed version is older than roughly 45 days or more than two upstream releases behind the latest yt-dlp release; then bump `versions.env`, rebuild, and verify a real `/extract` on the server.
- `VOD_EXTRACTOR_ALLOWED_EXTRACT_HOSTS` optionally overrides the `/extract` target-host allowlist (comma-separated). Default: YouTube domains only (`youtube.com`, `www.youtube.com`, `youtu.be`, `m.youtube.com`, `music.youtube.com`) — this service currently only serves the YouTube provider, and the allowlist keeps a hijacked/misused `/extract` from being pointed at arbitrary hosts.
