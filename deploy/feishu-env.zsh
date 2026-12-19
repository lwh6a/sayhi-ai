# 由两个启动脚本在构建完成后加载，不写入凭据文件。
export SAYHI_FEISHU_ENABLED=true
if [[ -z "${SAYHI_FEISHU_APP_ID:-}" ]]; then
    read -r 'SAYHI_FEISHU_APP_ID?飞书 App ID　　　　  '
fi
if [[ -z "${SAYHI_FEISHU_APP_SECRET:-}" ]]; then
    read -rs 'SAYHI_FEISHU_APP_SECRET?App Secret（不回显） '
    echo
fi
if [[ -z "$SAYHI_FEISHU_APP_ID" || -z "$SAYHI_FEISHU_APP_SECRET" ]]; then
    echo "需要企业自建应用的 App ID 和 App Secret。" >&2
    exit 2
fi
if [[ -z "${SAYHI_FEISHU_CHATS:-}" ]]; then
    read -r 'SAYHI_FEISHU_CHATS?允许的群 ID（首次直接回车） '
fi
if [[ -z "${SAYHI_FEISHU_USERS:-}" ]]; then
    read -r 'SAYHI_FEISHU_USERS?允许的用户 Open ID（首次直接回车） '
fi
export SAYHI_FEISHU_APP_ID SAYHI_FEISHU_APP_SECRET SAYHI_FEISHU_CHATS SAYHI_FEISHU_USERS
if [[ -z "$SAYHI_FEISHU_CHATS" || -z "$SAYHI_FEISHU_USERS" ]]; then
    echo "首次绑定请在飞书群里 @机器人 /绑定信息，取得两个 ID 后重启填写。"
fi
