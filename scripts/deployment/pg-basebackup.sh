#!/bin/bash
# ============================================
# SISM 物理基础备份脚本（pg_basebackup，PITR 恢复的基础）
# ============================================
# 用途: 在 postgres 容器内执行 pg_basebackup -X stream，把物理基础备份
#       取到宿主目录（按日期命名，30 天滚动保留）。
#       配合 WAL 归档（pg_wal_archive 卷）与 restore-wal-pitr.sh 可恢复到任意时间点。
# 使用: ./pg-basebackup.sh [run|list|cron|uncron|help]
# 定时任务: 0 3 * * 0 /opt/sism/scripts/pg-basebackup.sh run（每周日 03:00）
# ============================================

set -euo pipefail
set -o errtrace

# 颜色定义
RED='\033[0;31m'
GREEN='\033[0;32m'
YELLOW='\033[1;33m'
BLUE='\033[0;34m'
NC='\033[0m'

# 日志函数
log_info() {
    echo -e "[$(date '+%Y-%m-%d %H:%M:%S')] ${BLUE}[INFO]${NC} $1"
}

log_success() {
    echo -e "[$(date '+%Y-%m-%d %H:%M:%S')] ${GREEN}[SUCCESS]${NC} $1"
}

log_warn() {
    echo -e "[$(date '+%Y-%m-%d %H:%M:%S')] ${YELLOW}[WARN]${NC} $1"
}

log_error() {
    echo -e "[$(date '+%Y-%m-%d %H:%M:%S')] ${RED}[ERROR]${NC} $1"
}

# 配置变量
# 告警通道变量给默认值：脚本以 set -u 运行，未配置 webhook/邮件时取空串而非报错
WEBHOOK_URL="${WEBHOOK_URL:-}"
NOTIFY_EMAIL="${NOTIFY_EMAIL:-}"
# 凭据经容器内 PGPASSFILE 传递（与 backup-database.sh 的 PGPASSFILE 机制同款），
# 官方 postgres 镜像本地 socket 默认 trust，通常无需密码也能跑通，密码变量仅作兜底。
POSTGRES_CONTAINER="${POSTGRES_CONTAINER:-production-postgres-1}"
POSTGRES_USER="${POSTGRES_USER:-postgres}"
DB_PASSWORD="${DB_PASSWORD:-}"
BASEBACKUP_DIR="${BASEBACKUP_DIR:-/var/backups/sism/basebackup}"
BASEBACKUP_RETENTION_DAYS="${BASEBACKUP_RETENTION_DAYS:-30}"

# 异地目标变量（REMOTE_BACKUP_* 系列，风格同 backup-database.sh / backup-wal-sync.sh）
REMOTE_BACKUP_RSYNC_DEST="${REMOTE_BACKUP_RSYNC_DEST:-${RSYNC_DEST:-}}"
REMOTE_BACKUP_HOST="${REMOTE_BACKUP_HOST:-${REMOTE_HOST:-}}"
REMOTE_BACKUP_USER="${REMOTE_BACKUP_USER:-${REMOTE_USER:-root}}"
REMOTE_BACKUP_PATH="${REMOTE_BACKUP_PATH:-${REMOTE_PATH:-}}"

LOG_FILE="${LOG_FILE:-/var/log/sism/basebackup.log}"

ACTION="${1:-run}"
DATE_STAMP=$(date +%Y%m%d_%H%M%S)
BACKUP_PATH="${BASEBACKUP_DIR}/sism_base_${DATE_STAMP}"
CONTAINER_TMP="/tmp/sism-basebackup-${DATE_STAMP}"
HOST_PGPASS=""

# 宿主侧 pgpass 临时文件兜底清理（prepare_container_pgpass 产物；正常路径由下面函数清理）
trap '[[ -n "$HOST_PGPASS" ]] && rm -f "$HOST_PGPASS"' EXIT

# 确保备份目录存在
ensure_backup_dir() {
    if [[ ! -d "$BASEBACKUP_DIR" ]]; then
        mkdir -p "$BASEBACKUP_DIR"
        log_info "创建备份目录: $BASEBACKUP_DIR"
    fi
}

# 确保日志文件可写；不可写时退化为仅终端输出，避免日志目录缺失中断备份
ensure_log_file() {
    if [[ "$LOG_FILE" != "/dev/null" ]] && ! touch "$LOG_FILE" 2>/dev/null; then
        log_warn "日志文件不可写: ${LOG_FILE}，本次输出仅打印到终端"
        LOG_FILE="/dev/null"
    fi
}

# 检查 postgres 容器可用
check_container() {
    if ! docker exec "$POSTGRES_CONTAINER" pg_isready -U "$POSTGRES_USER" > /dev/null 2>&1; then
        log_error "postgres 容器不可用: $POSTGRES_CONTAINER"
        exit 1
    fi
    log_success "postgres 容器连接正常: $POSTGRES_CONTAINER"
}

# 在容器内准备 PGPASSFILE（DB_PASSWORD 非空时），结束后由 cleanup_container_tmp 清理。
# 凭据不进容器命令行（docker exec sh -c 的整串命令对容器内 ps 可见）：宿主侧 mktemp
# 写 PGPASSFILE 后 docker cp 进容器，宿主残留由 EXIT trap 兜底清理，容器内由
# cleanup_container_tmp 清理。
prepare_container_pgpass() {
    if [[ -n "$DB_PASSWORD" ]]; then
        HOST_PGPASS=$(mktemp -t sism-pgpass-XXXXXX)
        printf '*:*:*:%s:%s\n' "$POSTGRES_USER" "$DB_PASSWORD" > "$HOST_PGPASS"
        chmod 600 "$HOST_PGPASS"
        docker cp "$HOST_PGPASS" "$POSTGRES_CONTAINER:$CONTAINER_TMP.pgpass"
    fi
}

cleanup_container_tmp() {
    # 参数列表形式执行容器内 rm，不把路径拼进 sh -c 字符串（消除注入面）
    docker exec "$POSTGRES_CONTAINER" rm -rf "$CONTAINER_TMP" "$CONTAINER_TMP.pgpass" > /dev/null 2>&1 || true
}

# 执行物理基础备份：容器内 pg_basebackup -X stream -> docker cp 到宿主
run_basebackup() {
    ensure_backup_dir
    ensure_log_file
    check_container
    prepare_container_pgpass

    log_info "开始物理基础备份 (pg_basebackup -X stream)..."
    log_info "宿主目标: $BACKUP_PATH"

    if [[ -n "$DB_PASSWORD" ]]; then
        docker exec -e "PGPASSFILE=$CONTAINER_TMP.pgpass" "$POSTGRES_CONTAINER" \
            pg_basebackup \
                -U "$POSTGRES_USER" \
                -D "$CONTAINER_TMP" \
                -X stream \
                --checkpoint=fast \
                --verbose \
                >> "$LOG_FILE" 2>&1
    else
        docker exec "$POSTGRES_CONTAINER" \
            pg_basebackup \
                -U "$POSTGRES_USER" \
                -D "$CONTAINER_TMP" \
                -X stream \
                --checkpoint=fast \
                --verbose \
                >> "$LOG_FILE" 2>&1
    fi

    # 把容器内结果复制到宿主并核对关键文件
    mkdir -p "$BACKUP_PATH"
    docker cp "$POSTGRES_CONTAINER:$CONTAINER_TMP/." "$BACKUP_PATH/"

    if [[ ! -f "$BACKUP_PATH/backup_label" ]]; then
        log_error "备份结果缺少 backup_label，备份可能不完整: $BACKUP_PATH"
        cleanup_container_tmp
        rm -rf "$BACKUP_PATH"
        exit 1
    fi

    local wal_dir_size
    wal_dir_size=$(du -sk "$BACKUP_PATH/pg_wal" 2>/dev/null | cut -f1)
    if [[ "${wal_dir_size:-0}" -eq 0 ]]; then
        log_warn "备份内 pg_wal 目录为空，-X stream 的 WAL 可能未包含"
    fi

    cleanup_container_tmp

    local size
    size=$(du -sh "$BACKUP_PATH" | cut -f1)
    log_success "物理基础备份完成: $BACKUP_PATH ($size)"
    log_info "备份起止与 WAL 位置见 $BACKUP_PATH/backup_label"

    upload_to_remote
}

# 上传到远程存储 (可选，风格同 backup-database.sh)
upload_to_remote() {
    local marker
    marker=$(basename "$BACKUP_PATH")

    if [[ -n "$REMOTE_BACKUP_RSYNC_DEST" ]]; then
        log_info "同步基础备份到远程: $REMOTE_BACKUP_RSYNC_DEST"
        if rsync -a "$BACKUP_PATH" "${REMOTE_BACKUP_RSYNC_DEST%/}/$marker"; then
            log_success "rsync 同步成功"
        else
            log_error "rsync 同步失败"
            send_notification "WARN" "基础备份 rsync 同步失败: $marker"
        fi
    elif [[ -n "$REMOTE_BACKUP_HOST" && -n "$REMOTE_BACKUP_PATH" ]]; then
        log_info "上传基础备份到远程服务器: $REMOTE_BACKUP_HOST:$REMOTE_BACKUP_PATH"
        if tar -C "$BASEBACKUP_DIR" -czf "/tmp/${marker}.tar.gz" "$marker" \
            && scp -q "/tmp/${marker}.tar.gz" "${REMOTE_BACKUP_USER}@${REMOTE_BACKUP_HOST}:${REMOTE_BACKUP_PATH%/}/${marker}.tar.gz"; then
            rm -f "/tmp/${marker}.tar.gz"
            log_success "远程服务器上传成功"
        else
            rm -f "/tmp/${marker}.tar.gz" 2>/dev/null || true
            log_error "远程服务器上传失败"
            send_notification "WARN" "基础备份远程上传失败: $marker"
        fi
    fi
}

# 清理过期基础备份（30 天滚动）
cleanup_old_backups() {
    log_info "清理 $BASEBACKUP_RETENTION_DAYS 天前的基础备份..."

    local old_list deleted
    old_list=$(find "$BASEBACKUP_DIR" -maxdepth 1 -type d -name 'sism_base_*' -mtime "+$BASEBACKUP_RETENTION_DAYS" 2>/dev/null || true)
    if [[ -n "$old_list" ]]; then
        deleted=$(printf '%s\n' "$old_list" | wc -l | tr -d ' ')
        printf '%s\n' "$old_list" | while IFS= read -r d; do rm -rf "$d"; done
        log_info "已删除 $deleted 个旧基础备份"
    else
        log_info "没有需要清理的旧基础备份"
    fi
}

# 列出本地基础备份
list_backups() {
    echo
    echo "============================================"
    echo "物理基础备份列表: $BASEBACKUP_DIR"
    echo "============================================"
    if [[ ! -d "$BASEBACKUP_DIR" ]] || [[ -z "$(ls -A "$BASEBACKUP_DIR" 2>/dev/null)" ]]; then
        log_warn "备份目录为空或不存在"
        return 0
    fi
    ls -lht "$BASEBACKUP_DIR" | grep 'sism_base_' | awk '{print $9, $5, $6, $7, $8}'
    echo "总占用空间: $(du -sh "$BASEBACKUP_DIR" 2>/dev/null | cut -f1)"
    echo "============================================"
}

# 发送告警通知 (可选)
send_notification() {
    local status=$1
    local message=$2

    if [[ -n "$WEBHOOK_URL" ]]; then
        curl -s -X POST "$WEBHOOK_URL" \
            -H "Content-Type: application/json" \
            -d "{\"status\": \"$status\", \"message\": \"$message\", \"timestamp\": \"$(date -Iseconds)\"}" \
            > /dev/null 2>&1 || true
    fi

    if [[ -n "$NOTIFY_EMAIL" ]] && command -v mail &> /dev/null; then
        echo "$message" | mail -s "SISM 物理基础备份 - $status" "$NOTIFY_EMAIL" || true
    fi
}

# 安装定时任务（每周日 03:00）
install_cron() {
    log_info "安装物理基础备份定时任务（每周日 03:00）..."

    SCRIPT_PATH=$(readlink -f "$0")
    CRON_ENTRY="0 3 * * 0 $SCRIPT_PATH run >> $LOG_FILE 2>&1"

    if crontab -l 2>/dev/null | grep -q "$SCRIPT_PATH"; then
        log_warn "定时任务已存在"
        crontab -l | grep "$SCRIPT_PATH"
        return 0
    fi

    (crontab -l 2>/dev/null; echo "$CRON_ENTRY") | crontab -

    log_success "定时任务安装成功"
    log_info "Cron 条目: $CRON_ENTRY"
}

# 卸载定时任务
uninstall_cron() {
    log_info "卸载物理基础备份定时任务..."

    SCRIPT_PATH=$(readlink -f "$0")

    if ! crontab -l 2>/dev/null | grep -q "$SCRIPT_PATH"; then
        log_warn "未找到相关定时任务"
        return 0
    fi

    crontab -l | grep -v "$SCRIPT_PATH" | crontab -

    log_success "定时任务已卸载"
}

# 显示帮助
show_help() {
    echo "SISM 物理基础备份脚本 (pg_basebackup)"
    echo
    echo "用法: $0 [命令]"
    echo
    echo "命令:"
    echo "  run      - 执行物理基础备份 (默认)"
    echo "  list     - 列出本地基础备份"
    echo "  cron     - 安装每周日 03:00 定时备份"
    echo "  uncron   - 卸载定时任务"
    echo "  help     - 显示帮助"
    echo
    echo "环境变量 - 容器与连接:"
    echo "  POSTGRES_CONTAINER   - postgres 容器名 (默认: production-postgres-1)"
    echo "  POSTGRES_USER        - 数据库用户 (默认: postgres，官方镜像本地 socket 免密)"
    echo "  DB_PASSWORD          - 数据库密码（非空时经容器内 PGPASSFILE 传递）"
    echo
    echo "环境变量 - 备份配置:"
    echo "  BASEBACKUP_DIR           - 宿主备份目录 (默认: /var/backups/sism/basebackup)"
    echo "  BASEBACKUP_RETENTION_DAYS - 保留天数 (默认: 30)"
    echo
    echo "环境变量 - 异地目标 / 告警:"
    echo "  REMOTE_BACKUP_RSYNC_DEST - rsync 目标 (可选)"
    echo "  REMOTE_BACKUP_HOST/USER/PATH - scp 目标 (可选)"
    echo "  WEBHOOK_URL / NOTIFY_EMAIL - 告警通知 (可选)"
    echo
    echo "示例:"
    echo "  $0 run                          # 执行一次物理基础备份"
    echo "  $0 list                         # 查看已有基础备份"
    echo "  $0 cron                         # 安装每周日定时备份"
    echo "  POSTGRES_CONTAINER=my-pg $0 run # 指定容器执行"
}

# 主函数
main() {
    START_TIME=$(date +%s)

    case "$ACTION" in
        run)
            run_basebackup
            cleanup_old_backups
            send_notification "SUCCESS" "物理基础备份完成: $BACKUP_PATH"
            ;;
        list)
            list_backups
            ;;
        cron)
            install_cron
            ;;
        uncron)
            uninstall_cron
            ;;
        help|--help|-h)
            show_help
            exit 0
            ;;
        *)
            log_error "未知命令: $ACTION"
            show_help
            exit 1
            ;;
    esac

    END_TIME=$(date +%s)
    DURATION=$((END_TIME - START_TIME))
    log_info "耗时: ${DURATION}秒"
}

# 错误处理
trap 'log_error "物理基础备份过程中发生错误"; cleanup_container_tmp; send_notification "FAILED" "物理基础备份失败，请检查日志"' ERR

main "$@"
