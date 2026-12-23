# 上游同步约束

- MineKUmusic 客户端只保留个人音乐和全服音乐频道。
- 仅维护、构建和发布支持全服频道的客户端（见 modern26/targets.txt）及配套服务端。legacy 和 modern/versions 仅保留历史源码；modern/src 仍由 modern26 共用。
- 不恢复上游独立“一起听”、房间码、Firebase 房间、局域网房间页面或网络注册；同步上游时必须排除这些功能。
- 全服频道、共享会员账号、对应平台贡献优惠、收费确认、代理切服与退服暂停规则必须保留。
- README 只写功能与用法，更新记录放 Release。Release 保持简短，不写上游版本和提交号。
- GitHub Release 仅上传 `dist/release-v<版本>/*.jar` 和 `dist/MineKUmusic-<版本>-all.zip`，不要整目录上传。安装说明、更新日志和 SHA-256 清单保留在本地或 ZIP 内，不单独上传。
