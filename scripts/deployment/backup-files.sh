#!/bin/bash
# ============================================
# SISM 附件/导出卷备份脚本
# ============================================
# 用途: 把 backend_uploads（附件）与 backend_exports（导出文件）两个 docker 卷
#       打包为 tar.gz 到宿主备份目录，支持异地同步与告警。
#       数据库之外的文件数据（等保数据备份范围里的非结构化部分）由此脚本覆盖。
# 使用: ./backup-files.sh [run|list|cron|uncron|help]
# 定时任务: 30 2 * * * /opt/sism/scripts/backup-files.sh run（每日 02:30，错开 02:00 的库全备）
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
# 卷名带 compose 项目前缀，默认 production_ 前缀与生产部署一致；
# 多个卷用空格分隔，可通过 FILES_VOLUMES 覆盖。
COMPOSE_PROJECT="${COMPOSE_PROJECT_NAME:-production}"
FILES_VOLUMES="${FILES_VOLUMES:-${COMPOSE_PROJECT}_backend_uploads ${COMPOSE_PROJECT}_backend_exports}"
BACKUP_DIR="${BACKUP_DIR:-/var/backups/sism/files}"
BACKUP_RETENTION_DAYS="${BACKUP_RETENTION_DAYS:-30}"
LOG_FILE="${LOG_FILE:-/var/log/sism/backup-files.log}"

# 异地目标变量（REMOTE_BACKUP_* 系列，风格同 backup-database.sh / backup-wal-sync.sh）
REMOTE_BACKUP_RSYNC_DEST="${REMOTE_BACKUP_RSYNC_DEST:-${RSYNC_DEST:-}}"
REMOTE_BACKUP_HOST="${REMOTE_BACKUP_HOST:-${REMOTE_HOST:-}}"
REMOTE_BACKUP_USER="${REMOTE_BACKUP_USER:-${REMOTE_USER:-root}}"
REMOTE_BACKUP_PATH="${REMOTE_BACKUP_PATH:-${REMOTE_PATH:-}}"

ACTION="${1:-run}"
DATE_STAMP=$(date +%Y%m%d_%H%M%S)
BACKUP_FILE=""

# 确保备份目录存在
ensure_backup_dir() {
    if [[ ! -d "$BACKUP_DIR" ]]; then
        mkdir -p "$BACKUP_DIR"
        log_info "创建备份目录: $BACKUP_DIR"
    fi
}

# 打包单个卷: docker run --rm 挂卷进辅助镜像，tar 流到宿主文件
backup_volume() {
    local volume=$1
    local target="${BACKUP_DIR}/sism_${volume}_${DATE_STAMP}.tar.gz"
    BACKUP_FILE="$target"

    if ! docker volume inspect "$volume" > /dev/null 2>&1; then
        log_error "docker 卷不存在: ${volume}（请检查容器栈与卷名前缀）"
        exit 1
    fi

    log_info "开始打包卷: $volume"
    log_info "备份文件: $target"
    # 辅助镜像可配置（默认 alpine）：拉不到 docker.io 的服务器可指向本地已有镜像，
    # 如 postgres:16-alpine（含 busybox tar/gzip）。2026-12-07 生产实测 175 拉不到
    # docker.io/library/alpine（i/o timeout），cron 配 FILES_HELPER_IMAGE=postgres:16-alpine。
    docker run --rm -v "$volume":/src:ro "${FILES_HELPER_IMAGE:-alpine}" tar czf - -C / src > "$target"

    verify_backup "$target"
}

# 验证备份文件（gzip 完整性 + tar 可列表）
verify_backup() {
    local file=$1

    if [[ ! -s "$file" ]]; then
        log_error "备份文件为空: $file"
        exit 1
    fi

    if ! gzip -t "$file" 2>/dev/null; then
        log_error "备份文件损坏 (gzip 校验失败): $file"
        exit 1
    fi

    local entries
    entries=$(tar tzf "$file" 2>/dev/null | wc -l | tr -d ' ')
    local size
    size=$(du -h "$file" | cut -f1)
    log_success "备份文件验证通过: $file ($size, ${entries} 个条目)"
}

# 清理旧备份（30 天滚动）
cleanup_old_backups() {
    log_info "清理 $BACKUP_RETENTION_DAYS 天前的文件备份..."

    local deleted
    deleted=$(find "$BACKUP_DIR" -name 'sism_*.tar.gz' -mtime "+$BACKUP_RETENTION_DAYS" -delete -print 2>/dev/null | wc -l | tr -d ' ')
    if [[ "$deleted" -gt 0 ]]; then
        log_info "已删除 $deleted 个旧备份文件"
    else
        log_info "没有需要清理的旧备份文件"
    fi
}

# 上传到远程存储 (可选，风格同 backup-database.sh)
upload_to_remote() {
    [[ -n "$BACKUP_FILE" && -f "$BACKUP_FILE" ]] || return 0

    local filename
    filename=$(basename "$BACKUP_FILE")

    if [[ -n "$REMOTE_BACKUP_RSYNC_DEST" ]]; then
        log_info "同步备份到远程: $REMOTE_BACKUP_RSYNC_DEST"
        if rsync -az --timeout=120 "$BACKUP_FILE" "${REMOTE_BACKUP_RSYNC_DEST%/}/"; then
            log_success "rsync 同步成功"
        else
            log_error "rsync 同步失败"
            send_notification "WARN" "文件备份 rsync 同步失败: $filename"
        fi
    elif [[ -n "$REMOTE_BACKUP_HOST" && -n "$REMOTE_BACKUP_PATH" ]]; then
        log_info "上传备份到远程服务器: $REMOTE_BACKUP_HOST:$REMOTE_BACKUP_PATH"
        if scp -q "$BACKUP_FILE" "${REMOTE_BACKUP_USER}@${REMOTE_BACKUP_HOST}:${REMOTE_BACKUP_PATH%/}/$filename"; then
            log_success "远程服务器上传成功"
        else
            log_error "远程服务器上传失败"
            send_notification "WARN" "文件备份远程上传失败: $filename"
        fi
    fi
}

# 列出本地文件备份
list_backups() {
    echo
    echo "============================================"
    echo "文件备份列表: $BACKUP_DIR"
    echo "============================================"
    if [[ ! -d "$BACKUP_DIR" ]] || [[ -z "$(ls -A "$BACKUP_DIR" 2>/dev/null)" ]]; then
        log_warn "备份目录为空或不存在"
        return 0
    fi
    ls -lht "$BACKUP_DIR"/sism_*.tar.gz 2>/dev/null | awk '{print $9, $5, $6, $7, $8}'
    echo "总占用空间: $(du -sh "$BACKUP_DIR" 2>/dev/null | cut -f1)"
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
        echo "$message" | mail -s "SISM 文件备份 - $status" "$NOTIFY_EMAIL" || true
    fi
}

# 安装定时任务（每日 02:30）
install_cron() {
    log_info "安装文件备份定时任务（每日 02:30）..."

    SCRIPT_PATH=$(readlink -f "$0")
    CRON_ENTRY="30 2 * * * $SCRIPT_PATH run >> $LOG_FILE 2>&1"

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
    log_info "卸载文件备份定时任务..."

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
    echo "SISM 附件/导出卷备份脚本"
    echo
    echo "用法: $0 [命令]"
    echo
    echo "命令:"
    echo "  run      - 打包全部目标卷并同步异地 (默认)"
    echo "  list     - 列出本地文件备份"
    echo "  cron     - 安装每日 02:30 定时备份"
    echo "  uncron   - 卸载定时任务"
    echo "  help     - 显示帮助"
    echo
    echo "环境变量 - 备份配置:"
    echo "  COMPOSE_PROJECT_NAME - compose 项目前缀 (默认: production)"
    echo "  FILES_VOLUMES        - 目标卷列表 (默认: \${项目}_backend_uploads \${项目}_backend_exports)"
    echo "  BACKUP_DIR           - 宿主备份目录 (默认: /var/backups/sism/files)"
    echo "  BACKUP_RETENTION_DAYS - 保留天数 (默认: 30)"
    echo "  FILES_HELPER_IMAGE   - 打包辅助镜像 (默认: alpine；拉不到 docker.io 的服务器"
    echo "                         可配本地已有镜像，如 postgres:16-alpine)"
    echo
    echo "环境变量 - 异地目标 / 告警:"
    echo "  REMOTE_BACKUP_RSYNC_DEST - rsync 目标 (可选)"
    echo "  REMOTE_BACKUP_HOST/USER/PATH - scp 目标 (可选)"
    echo "  WEBHOOK_URL / NOTIFY_EMAIL - 告警通知 (可选)"
    echo
    echo "示例:"
    echo "  $0 run                                  # 打包附件与导出卷"
    echo "  $0 list                                 # 查看已有文件备份"
    echo "  $0 cron                                 # 安装每日定时备份"
    echo "  FILES_VOLUMES=my_backend_uploads $0 run # 只备份指定卷"
}

# 主函数
main() {
    START_TIME=$(date +%s)

    case "$ACTION" in
        run)
            ensure_backup_dir
            local volume
            for volume in $FILES_VOLUMES; do
                backup_volume "$volume"
                upload_to_remote
            done
            cleanup_old_backups
            send_notification "SUCCESS" "文件备份完成: $FILES_VOLUMES -> $BACKUP_DIR"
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
trap 'log_error "文件备份过程中发生错误"; send_notification "FAILED" "文件备份失败，请检查日志"' ERR

main "$@"
