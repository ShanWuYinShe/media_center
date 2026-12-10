# media 站部署入口。版本唯一来源是 versions.env：GNU make include 导入后
# 由下方裸 export 整体导出，compose 变量替换与 build args（GO_VERSION 等）
# 即读到统一值；调用方显式传入时以传入值为准。

-include versions.env
export

COMPOSE := docker compose
GIT_VERSION ?= $(shell git -C .. describe --always --tags --dirty 2>/dev/null || echo dev)
export IMAGE_TAG ?= $(GIT_VERSION)

SERVICES := nginx media_server vod_extractor bgutil_pot

.DEFAULT_GOAL := help
.PHONY: help $(SERVICES) build up restart logs ps backup cookies-refresh

KNOWN_TARGETS := help build up restart logs ps backup cookies-refresh

# 变长服务名目标的兜底规则（make build nginx 里的 "nginx" 不是 make 目标）。
# 必须校验：无守卫时拼错目标（make buil nginx）会静默成功退出 0。
%:
	@if ! echo " $(KNOWN_TARGETS) $(SERVICES) " | grep -q " $@ "; then \
		echo "make: *** 未知目标 '$@'。可用: make {build|up|restart|logs} <服务> 或 $(KNOWN_TARGETS)"; \
		exit 1; \
	fi

help: ## 显示帮助
	@grep -hE '^[a-zA-Z_-]+:.*?## ' $(MAKEFILE_LIST) | awk 'BEGIN{FS=":.*?## "}{printf "  \033[36mmake %-22s\033[0m %s\n",$$1,$$2}'
	@echo '  变长参数用法: make build <svc...> / make up <svc...> / make restart <svc...> / make logs <svc...>'

build: ## 构建指定服务镜像: make build nginx media_server
	$(COMPOSE) build $(filter-out $@,$(MAKECMDGOALS))

up: ## 重建指定容器(不牵连依赖): make up nginx
	$(COMPOSE) up -d --no-deps $(filter-out $@,$(MAKECMDGOALS))

restart: ## 重启指定容器: make restart media_server
	$(COMPOSE) restart $(filter-out $@,$(MAKECMDGOALS))

logs: ## 跟踪指定服务日志: make logs nginx
	$(COMPOSE) logs -f $(filter-out $@,$(MAKECMDGOALS))

ps: ## 查看服务状态
	$(COMPOSE) ps

cookies-refresh: ## 刷新 YouTube cookies 会话（用现有 cookies 完成一次真实解析让 yt-dlp 回写新 token，无需浏览器）
	@bash scripts/cookies-refresh.sh

backup: ## 备份 catalog 到宿主 backups/（经 /internal/catalog/export 导出 JSON，可用 import 回放）
	@mkdir -p backups && \
	STAMP=$$(date +%Y%m%d-%H%M%S) && \
	TMP="backups/.catalog-$$STAMP.tmp" && \
	$(COMPOSE) exec -T media_server sh -c 'wget -qO- --header "X-Internal-Token: $$MEDIA_SERVER_INTERNAL_TOKEN" http://127.0.0.1:8787/internal/catalog/export' > "$$TMP" \
	|| { rm -f "backups/.catalog-$$STAMP.tmp"; echo "backup 失败:确认容器在运行且 .env 已配置 MEDIA_SERVER_INTERNAL_TOKEN" >&2; exit 1; } \
	&& install -m 600 "$$TMP" "backups/catalog-$$STAMP.json" \
	&& rm -f "$$TMP" \
	&& echo "backup OK: backups/catalog-$$STAMP.json"
