#!/bin/bash
# ============================================
# SISM PITR 恢复脚本（基础备份 + WAL 归档恢复到指定时间点）
# ============================================
# 用途: 从 pg-basebackup.sh 产出的物理基础备份出发，结合 pg_wal_archive
#       归档 WAL，在独立临时容器里恢复到目标时间点（recovery_target_time），
#       或回放到归档 WAL 的末尾（--latest）。
# 使用:
#   ./restore-wal-pitr.sh --basebackup <备份目录> --archive <WAL归档目录> --target-time "YYYY-MM-DD HH:MM:SS+08" [--yes]
#   ./restore-wal-pitr.sh --basebackup <备份目录> --archive <WAL归档目录> --latest [--yes]
# 安全: 只往独立恢复容器写入数据，绝不触碰生产 postgres_data 卷。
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
POSTGRES_IMAGE="${POSTGRES_IMAGE:-postgres:16-alpine}"
RESTORE_CONTAINER="${RESTORE_CONTAINER:-sism-pitr-restore}"
RESTORE_PORT="${RESTORE_PORT:-15434}"
RESTORE_WORK_DIR="${RESTORE_WORK_DIR:-/var/backups/sism/pitr}"
RECOVERY_TIMEOUT="${RECOVERY_TIMEOUT:-600}"
# 恢复控制查询用的超级用户名：官方镜像以 POSTGRES_USER 初始化时无 postgres 角色，
# 需与源集群的超级用户一致（如 sism_user / testuser）
RESTORE_SUPERUSER="${RESTORE_SUPERUSER:-postgres}"

BASEBACKUP_PATH=""
ARCHIVE_DIR=""
TARGET_TIME=""
LATEST=false
ASSUME_YES=false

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
        echo "$message" | mail -s "SISM PITR 恢复 - $status" "$NOTIFY_EMAIL" || true
    fi
}

show_help() {
    echo "SISM PITR 恢复脚本（基础备份 + WAL 归档 -> 指定时间点）"
    echo
    echo "用法:"
    echo "  $0 --basebackup <目录> --archive <目录> --target-time \"2026-12-06 10:00:00+08\" [--yes]"
    echo "  $0 --basebackup <目录> --archive <目录> --latest [--yes]"
    echo
    echo "必需参数:"
    echo "  --basebackup <目录>  pg-basebackup.sh 产出的基础备份目录（含 backup_label）"
    echo "  --archive <目录>     pg_wal_archive 卷对应的宿主 WAL 归档目录"
    echo "  --target-time <时间> 恢复到的目标时间点（带时区，如 \"2026-12-06 10:00:00+08\"）"
    echo "  --latest             不设目标时间，回放到归档 WAL 末尾"
    echo
    echo "可选参数:"
    echo "  --yes                跳过交互确认（供自动化演练使用）"
    echo "  --help               显示帮助"
    echo
    echo "环境变量:"
    echo "  POSTGRES_IMAGE   - 恢复容器镜像 (默认: postgres:16-alpine)"
    echo "  RESTORE_CONTAINER- 恢复容器名 (默认: sism-pitr-restore)"
    echo "  RESTORE_PORT     - 宿主映射端口 (默认: 15434)"
    echo "  RESTORE_WORK_DIR - 恢复工作目录 (默认: /var/backups/sism/pitr)"
    echo "  RECOVERY_TIMEOUT - 等待恢复完成的超时秒数 (默认: 600)"
    echo "  RESTORE_SUPERUSER- 源集群超级用户 (默认: postgres，POSTGRES_USER 自定义时需同步指定)"
    echo "  WEBHOOK_URL / NOTIFY_EMAIL - 告警通知 (可选)"
    echo
    echo "示例:"
    echo "  $0 --basebackup /var/backups/sism/basebackup/sism_base_20261206_030000 \\"
    echo "     --archive /var/lib/docker/volumes/production_pg_wal_archive/_data \\"
    echo "     --target-time \"2026-12-06 10:00:00+08\""
}

parse_args() {
    while [[ $# -gt 0 ]]; do
        case "$1" in
            --help|-h)
                show_help
                exit 0
                ;;
            --basebackup)
                BASEBACKUP_PATH="$2"
                shift 2
                ;;
            --archive)
                ARCHIVE_DIR="$2"
                shift 2
                ;;
            --target-time)
                TARGET_TIME="$2"
                shift 2
                ;;
            --latest)
                LATEST=true
                shift
                ;;
            --yes|-y)
                ASSUME_YES=true
                shift
                ;;
            *)
                log_error "未知参数: $1"
                show_help
                exit 1
                ;;
        esac
    done

    if [[ -z "$BASEBACKUP_PATH" || -z "$ARCHIVE_DIR" ]]; then
        log_error "缺少必需参数 --basebackup / --archive"
        show_help
        exit 1
    fi
    if [[ -z "$TARGET_TIME" ]] && [[ "$LATEST" != true ]]; then
        log_error "必须指定 --target-time 或 --latest 之一"
        show_help
        exit 1
    fi
    if [[ -n "$TARGET_TIME" && "$LATEST" == true ]]; then
        log_error "--target-time 与 --latest 只能二选一"
        exit 1
    fi
    if [[ ! -f "$BASEBACKUP_PATH/backup_label" ]]; then
        log_error "基础备份目录无效（缺少 backup_label）: $BASEBACKUP_PATH"
        exit 1
    fi
    if [[ ! -d "$ARCHIVE_DIR" ]]; then
        log_error "WAL 归档目录不存在: $ARCHIVE_DIR"
        exit 1
    fi
}

# 恢复前确认：明确列出动作与影响面，交互输入 yes 才继续
confirm_restore() {
    echo
    echo "============================================"
    echo "即将执行 PITR 恢复"
    echo "--------------------------------------------"
    echo "基础备份:  $BASEBACKUP_PATH"
    echo "WAL 归档:  $ARCHIVE_DIR"
    echo "目标时间:  ${TARGET_TIME:-（无，回放到归档 WAL 末尾）}"
    echo "恢复容器:  $RESTORE_CONTAINER (端口 127.0.0.1:$RESTORE_PORT -> 5432)"
    echo "恢复目录:  $RESTORE_WORK_DIR/data（基础备份会复制到这里，不影响源备份）"
    echo "--------------------------------------------"
    echo "该操作只写入独立恢复容器与恢复目录，不改动生产 postgres_data 卷。"
    echo "============================================"
    if [[ "$ASSUME_YES" == true ]]; then
        log_info "--yes 已指定，跳过交互确认"
        return 0
    fi
    read -r -p "确认继续请输入 yes: " reply
    if [[ "$reply" != "yes" ]]; then
        log_info "未确认，已取消恢复"
        exit 0
    fi
}

# 准备恢复数据目录：复制基础备份 + 写 recovery 设置
prepare_restore_dir() {
    local data_dir="$RESTORE_WORK_DIR/data"

    log_info "准备恢复目录: $data_dir"
    rm -rf "$RESTORE_WORK_DIR"
    mkdir -p "$RESTORE_WORK_DIR"

    cp -a "$BASEBACKUP_PATH" "$data_dir"
    chmod 700 "$data_dir" 2>/dev/null || log_warn "chmod 700 失败（恢复容器若因权限退出请检查目录属主）"

    log_info "写入恢复设置 (postgresql.auto.conf + recovery.signal)..."
    {
        echo "# 由 restore-wal-pitr.sh 生成 $(date '+%Y-%m-%d %H:%M:%S')"
        echo "restore_command = 'cp /archive/%f %p'"
        if [[ -n "$TARGET_TIME" ]]; then
            echo "recovery_target_time = '$TARGET_TIME'"
            echo "recovery_target_action = 'promote'"
            echo "recovery_target_timeline = 'current'"
        else
            echo "recovery_target_action = 'promote'"
        fi
    } >> "$data_dir/postgresql.auto.conf"
    touch "$data_dir/recovery.signal"

    log_success "恢复目录就绪"
}

# 等待恢复容器可连接，并视模式结束恢复（target-time 自动 promote；latest 手动结束回放）
wait_recovery_done() {
    log_info "等待恢复回放（超时 ${RECOVERY_TIMEOUT}s）..."
    local waited=0
    while true; do
        if docker exec "$RESTORE_CONTAINER" pg_isready -q -U postgres > /dev/null 2>&1; then
            break
        fi
        if [[ $waited -ge $RECOVERY_TIMEOUT ]]; then
            log_error "等待恢复完成超时（${RECOVERY_TIMEOUT}s）。排查建议:"
            log_error "  docker logs $RESTORE_CONTAINER | tail -50"
            exit 1
        fi
        sleep 5
        waited=$((waited + 5))
        if (( waited % 60 == 0 )); then
            log_info "已等待 ${waited}s，仍在恢复或启动中..."
        fi
    done

    if [[ "$LATEST" == true ]] && [[ "$(docker exec "$RESTORE_CONTAINER" psql -qAt -U "$RESTORE_SUPERUSER" -d postgres -c "SELECT pg_is_in_recovery()" 2>/dev/null || echo t)" == "t" ]]; then
        # --latest 模式：归档 WAL 已回放到末尾，主动结束恢复并提升为主
        log_info "归档 WAL 回放完毕，结束恢复提升为主 (pg_wal_replay_done)..."
        docker exec "$RESTORE_CONTAINER" psql -qAt -U "$RESTORE_SUPERUSER" -d postgres -c "SELECT pg_wal_replay_done()" > /dev/null
    fi
}

# 启动恢复容器并等待恢复完成
start_restore_container() {
    log_info "启动恢复容器 $RESTORE_CONTAINER (镜像 $POSTGRES_IMAGE, 端口 127.0.0.1:$RESTORE_PORT)..."
    docker rm -f "$RESTORE_CONTAINER" > /dev/null 2>&1 || true
    docker run -d --name "$RESTORE_CONTAINER" \
        -p "127.0.0.1:${RESTORE_PORT}:5432" \
        -v "$ARCHIVE_DIR":/archive:ro \
        -v "$RESTORE_WORK_DIR/data":/var/lib/postgresql/data \
        "$POSTGRES_IMAGE" > /dev/null

    wait_recovery_done

    local in_recovery reached_lsn reached_time
    in_recovery=$(docker exec "$RESTORE_CONTAINER" psql -qAt -U "$RESTORE_SUPERUSER" -d postgres -c "SELECT pg_is_in_recovery()" 2>/dev/null || echo unknown)
    reached_lsn=$(docker exec "$RESTORE_CONTAINER" psql -qAt -U "$RESTORE_SUPERUSER" -d postgres -c "SELECT pg_last_wal_replay_lsn()" 2>/dev/null || true)
    reached_time=$(docker exec "$RESTORE_CONTAINER" psql -qAt -U "$RESTORE_SUPERUSER" -d postgres -c "SELECT pg_last_xact_replay_timestamp()" 2>/dev/null || true)
    if [[ "$in_recovery" == "t" ]]; then
        log_error "恢复容器仍处于回放状态，未达预期"
        exit 1
    fi
    log_success "PITR 恢复完成，已提升为主"
    log_info "回放终点 LSN: $reached_lsn, 最后回放事务时间: $reached_time"
    log_info "连接地址: postgresql://127.0.0.1:${RESTORE_PORT}/ （验证通过后执行 docker stop $RESTORE_CONTAINER 清理）"
}

# 清理恢复容器（保留恢复目录供人工核查）
cleanup_container() {
    docker rm -f "$RESTORE_CONTAINER" > /dev/null 2>&1 || true
}

# 主函数
main() {
    parse_args "$@"
    confirm_restore

    START_TIME=$(date +%s)

    if docker ps --format '{{.Names}}' | grep -qx 'postgres'; then
        log_warn "检测到本机存在名为 postgres 的容器，恢复容器名与其不同，不会相互影响"
    fi

    prepare_restore_dir
    trap 'log_error "PITR 恢复过程中发生错误"; cleanup_container; send_notification "FAILED" "PITR 恢复失败，请检查日志"' ERR
    start_restore_container
    send_notification "SUCCESS" "PITR 恢复完成: 目标=${TARGET_TIME:-latest}, 容器=$RESTORE_CONTAINER, 端口=$RESTORE_PORT"

    END_TIME=$(date +%s)
    DURATION=$((END_TIME - START_TIME))
    log_info "恢复耗时: ${DURATION}秒（此即本次演练实测 RTO）"
    log_info "演练记录请写明: 基础备份时间点 / 目标时间 / 实测耗时 / 数据校验结果"
}

main "$@"
