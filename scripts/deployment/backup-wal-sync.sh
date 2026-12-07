#!/bin/bash
# ============================================
# SISM WAL 归档同步脚本（异地实时备份的落地环节）
# ============================================
# 用途: 把 postgres 容器 pg_wal_archive 卷中尚未同步的 WAL 段同步到异地目标，
#       并按保留策略清理本地已同步的旧 WAL 段。
# 使用: ./backup-wal-sync.sh [sync|status|cron|uncron|help]
# 定时任务: */5 * * * * /opt/sism/scripts/backup-wal-sync.sh sync
# 依赖: 配合 docker-compose.yml 中 postgres 服务的 archive_mode=on 使用。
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
# WAL 归档来源：
#   1) 优先使用 docker 卷（与 docker-compose.yml 的 pg_wal_archive 具名卷对应，
#      卷名带 compose 项目前缀，默认 production_pg_wal_archive）
#   2) 若 docker volume inspect 不到，回退到 WAL_ARCHIVE_DIR 指定的宿主目录
WAL_VOLUME="${WAL_VOLUME:-${COMPOSE_PROJECT_NAME:-production}_pg_wal_archive}"
WAL_ARCHIVE_DIR="${WAL_ARCHIVE_DIR:-}"
WAL_STATE_DIR="${WAL_STATE_DIR:-/var/backups/sism/wal-sync}"
WAL_RETENTION_DAYS="${WAL_RETENTION_DAYS:-7}"

# 异地目标变量（REMOTE_BACKUP_* 系列，与 backup-database.sh 的异地变量同风格）：
#   REMOTE_BACKUP_RSYNC_DEST  - rsync 目标，如 backup@remote:/srv/sism/wal
#   REMOTE_BACKUP_HOST + REMOTE_BACKUP_PATH (+ REMOTE_BACKUP_USER, 默认 root) - scp 目标
#   为兼容已有部署，若 REMOTE_BACKUP_* 未配置则回退到 backup-database.sh 的
#   RSYNC_DEST / REMOTE_HOST+REMOTE_PATH。
REMOTE_BACKUP_RSYNC_DEST="${REMOTE_BACKUP_RSYNC_DEST:-${RSYNC_DEST:-}}"
REMOTE_BACKUP_HOST="${REMOTE_BACKUP_HOST:-${REMOTE_HOST:-}}"
REMOTE_BACKUP_USER="${REMOTE_BACKUP_USER:-${REMOTE_USER:-root}}"
REMOTE_BACKUP_PATH="${REMOTE_BACKUP_PATH:-${REMOTE_PATH:-}}"

LOG_FILE="${LOG_FILE:-/var/log/sism/wal-sync.log}"
STATE_FILE="${WAL_STATE_DIR}/synced.state"

ACTION="${1:-sync}"

# 确保状态目录存在
ensure_state_dir() {
    if [[ ! -d "$WAL_STATE_DIR" ]]; then
        mkdir -p "$WAL_STATE_DIR"
        log_info "创建 WAL 同步状态目录: $WAL_STATE_DIR"
    fi
    if [[ ! -f "$STATE_FILE" ]]; then
        touch "$STATE_FILE"
    fi
}

# 解析 WAL 归档目录：优先显式指定，否则从 docker 卷解析
resolve_archive_dir() {
    if [[ -n "$WAL_ARCHIVE_DIR" ]]; then
        if [[ ! -d "$WAL_ARCHIVE_DIR" ]]; then
            log_error "WAL_ARCHIVE_DIR 不存在: $WAL_ARCHIVE_DIR"
            exit 1
        fi
        return 0
    fi

    local mountpoint
    mountpoint=$(docker volume inspect --format '{{.Mountpoint}}' "$WAL_VOLUME" 2>/dev/null || true)
    if [[ -z "$mountpoint" ]]; then
        log_error "未找到 docker 卷 ${WAL_VOLUME}，请检查容器栈是否已启动，或用 WAL_ARCHIVE_DIR 直接指定归档目录"
        exit 1
    fi
    WAL_ARCHIVE_DIR="$mountpoint"
    log_info "WAL 归档目录: $WAL_ARCHIVE_DIR (docker 卷 $WAL_VOLUME)"
}

# 列出归档目录中尚未同步的 WAL 文件（段文件 24 位十六进制，以及 .backup / .history 伴随文件）
list_unsynced() {
    find "$WAL_ARCHIVE_DIR" -maxdepth 1 -type f -regextype posix-extended \
        -regex '.*/[0-9A-Fa-f]{24}(\.[0-9A-F]{8}\.backup)?(\.history)?' \
        -printf '%f\n' 2>/dev/null | sort > /tmp/sism-wal-all.$$ || \
        find "$WAL_ARCHIVE_DIR" -maxdepth 1 -type f -name '[0-9A-Fa-f]*' -exec basename {} \; 2>/dev/null | sort > /tmp/sism-wal-all.$$

    sort -u "$STATE_FILE" > /tmp/sism-wal-synced.$$
    comm -23 /tmp/sism-wal-all.$$ /tmp/sism-wal-synced.$$ > /tmp/sism-wal-pending.$$ || true
    rm -f /tmp/sism-wal-all.$$ /tmp/sism-wal-synced.$$
}

# 同步单个文件到异地目标
transfer_file() {
    local file=$1
    local src="${WAL_ARCHIVE_DIR}/${file}"

    if [[ -n "$REMOTE_BACKUP_RSYNC_DEST" ]]; then
        rsync -a --timeout=60 "$src" "${REMOTE_BACKUP_RSYNC_DEST%/}/$file"
    elif [[ -n "$REMOTE_BACKUP_HOST" && -n "$REMOTE_BACKUP_PATH" ]]; then
        scp -q "$src" "${REMOTE_BACKUP_USER}@${REMOTE_BACKUP_HOST}:${REMOTE_BACKUP_PATH%/}/$file"
    else
        log_error "未配置异地同步目标（REMOTE_BACKUP_RSYNC_DEST 或 REMOTE_BACKUP_HOST+REMOTE_BACKUP_PATH）"
        exit 1
    fi
}

# 核心：同步未传输的 WAL 段
sync_wal() {
    resolve_archive_dir
    ensure_state_dir

    local pending_count total
    list_unsynced
    pending_count=$(wc -l < /tmp/sism-wal-pending.$$ | tr -d ' ')

    if [[ "$pending_count" -eq 0 ]]; then
        rm -f /tmp/sism-wal-pending.$$
        log_info "没有需要同步的 WAL 段"
        return 0
    fi

    log_info "待同步 WAL 段数量: $pending_count"
    local failed=0 synced=0
    while IFS= read -r walfile; do
        if transfer_file "$walfile"; then
            echo "$walfile" >> "$STATE_FILE"
            synced=$((synced + 1))
        else
            log_error "WAL 段同步失败: $walfile"
            failed=$((failed + 1))
        fi
    done < /tmp/sism-wal-pending.$$
    rm -f /tmp/sism-wal-pending.$$

    total=$(wc -l < "$STATE_FILE" | tr -d ' ')
    if [[ $failed -gt 0 ]]; then
        log_error "本轮同步完成: 成功 $synced 个, 失败 $failed 个（失败段将在下轮重试）"
        send_notification "FAILED" "WAL 同步部分失败: 成功 $synced, 失败 ${failed}，请检查日志"
        exit 1
    fi
    log_success "本轮同步完成: $synced 个，累计已同步 $total 个"
    if [[ $synced -gt 0 ]]; then
        send_notification "SUCCESS" "WAL 同步完成: 本轮 $synced 个段已同步到异地"
    fi
}

# 清理本地已同步且超过保留期的 WAL 段；未同步的旧段只告警不删除，避免破坏 PITR 链
cleanup_old_wal() {
    log_info "清理本地 $WAL_RETENTION_DAYS 天前且已同步的 WAL 段..."

    local deleted=0 walfile mtime
    while IFS= read -r walfile; do
        local path="${WAL_ARCHIVE_DIR}/${walfile}"
        [[ -f "$path" ]] || continue
        mtime=$(stat -c %Y "$path" 2>/dev/null || stat -f %m "$path" 2>/dev/null || echo 0)
        if (( mtime > 0 )) && (( $(date +%s) - mtime > WAL_RETENTION_DAYS * 86400 )); then
            rm -f "$path"
            deleted=$((deleted + 1))
        fi
    done < "$STATE_FILE"

    # 归档目录里超过保留期但未同步的段：只告警，不删除
    local stale_unsynced
    stale_unsynced=$(find "$WAL_ARCHIVE_DIR" -maxdepth 1 -type f -name '[0-9A-Fa-f]*' -mtime "+$WAL_RETENTION_DAYS" 2>/dev/null | wc -l | tr -d ' ')
    if [[ "${stale_unsynced:-0}" -gt 0 ]]; then
        log_warn "有 $stale_unsynced 个超过 ${WAL_RETENTION_DAYS} 天但未确认同步成功的 WAL 段，已保留，请检查异地目标连通性"
    fi

    if [[ $deleted -gt 0 ]]; then
        log_info "已删除 $deleted 个本地旧 WAL 段"
    else
        log_info "没有需要清理的本地 WAL 段"
    fi
}

# 显示同步状态
show_status() {
    resolve_archive_dir
    ensure_state_dir
    local archive_count state_count
    archive_count=$(find "$WAL_ARCHIVE_DIR" -maxdepth 1 -type f -name '[0-9A-Fa-f]*' 2>/dev/null | wc -l | tr -d ' ')
    state_count=$(sort -u "$STATE_FILE" | wc -l | tr -d ' ')

    echo
    echo "============================================"
    echo "WAL 归档同步状态"
    echo "============================================"
    echo "本地归档目录: $WAL_ARCHIVE_DIR"
    echo "本地归档段数: $archive_count"
    echo "已同步段数:   $state_count"
    echo "同步目标:"
    if [[ -n "$REMOTE_BACKUP_RSYNC_DEST" ]]; then
        echo "  rsync -> $REMOTE_BACKUP_RSYNC_DEST"
    elif [[ -n "$REMOTE_BACKUP_HOST" && -n "$REMOTE_BACKUP_PATH" ]]; then
        echo "  scp   -> ${REMOTE_BACKUP_USER}@${REMOTE_BACKUP_HOST}:${REMOTE_BACKUP_PATH}"
    else
        echo "  （未配置）"
    fi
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
        echo "$message" | mail -s "SISM WAL 同步 - $status" "$NOTIFY_EMAIL" || true
    fi
}

# 安装定时任务（每 5 分钟）
install_cron() {
    log_info "安装 WAL 同步定时任务（每 5 分钟）..."

    SCRIPT_PATH=$(readlink -f "$0")
    CRON_ENTRY="*/5 * * * * $SCRIPT_PATH sync >> $LOG_FILE 2>&1"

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
    log_info "卸载 WAL 同步定时任务..."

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
    echo "SISM WAL 归档同步脚本"
    echo
    echo "用法: $0 [命令]"
    echo
    echo "命令:"
    echo "  sync     - 同步未传输的 WAL 段并清理本地旧段 (默认)"
    echo "  status   - 显示本地归档与同步状态"
    echo "  cron     - 安装每 5 分钟同步定时任务"
    echo "  uncron   - 卸载同步定时任务"
    echo "  help     - 显示帮助"
    echo
    echo "环境变量 - WAL 归档来源:"
    echo "  WAL_VOLUME           - pg_wal_archive 具名卷 (默认: \${COMPOSE_PROJECT_NAME:-production}_pg_wal_archive)"
    echo "  WAL_ARCHIVE_DIR      - 直接指定宿主归档目录（优先于卷解析）"
    echo "  WAL_STATE_DIR        - 同步状态目录 (默认: /var/backups/sism/wal-sync)"
    echo "  WAL_RETENTION_DAYS   - 本地已同步 WAL 保留天数 (默认: 7)"
    echo
    echo "环境变量 - 异地目标 (REMOTE_BACKUP_* 系列，兼容 backup-database.sh 的 RSYNC_DEST/REMOTE_HOST):"
    echo "  REMOTE_BACKUP_RSYNC_DEST - rsync 目标 (推荐)"
    echo "  REMOTE_BACKUP_HOST       - scp 远端主机"
    echo "  REMOTE_BACKUP_USER       - scp 远端用户 (默认: root)"
    echo "  REMOTE_BACKUP_PATH       - scp 远端目录"
    echo
    echo "环境变量 - 告警通知 (可选):"
    echo "  WEBHOOK_URL          - Webhook 通知 URL"
    echo "  NOTIFY_EMAIL         - 邮件通知地址"
    echo
    echo "示例:"
    echo "  $0 sync                                       # 执行一轮同步"
    echo "  $0 status                                     # 查看同步状态"
    echo "  REMOTE_BACKUP_RSYNC_DEST=backup@r:/srv/wal $0 sync"
    echo "  $0 cron                                       # 安装每 5 分钟定时同步"
}

# 主函数
main() {
    START_TIME=$(date +%s)

    case "$ACTION" in
        sync)
            sync_wal
            cleanup_old_wal
            ;;
        status)
            show_status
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
trap 'log_error "WAL 同步过程中发生错误"; send_notification "FAILED" "WAL 同步失败，请检查日志"' ERR

main "$@"
