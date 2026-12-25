# private-call 0.3.0

面向两人音视频/屏幕共享：Axum 仅处理房间鉴权、临时 TURN 凭证和信令；coturn 中继加密后的 WebRTC 流量。服务端不创建媒体 PeerConnection，不终结 DTLS-SRTP。

架构

  Web / Android A ── HTTPS/WSS ── Axum ── HTTPS/WSS ── Web / Android B
         │                         只转发 offer/answer/ICE               │
         └──────── TURN relay-only ───── coturn ─── TURN relay-only ────┘

部署

1. 安装 coturn，按 server/deploy/coturn.conf 配置，使用环境变量注入 TURN_REALM 与 TURN_SHARED_SECRET（至少32字节随机值）。不要将秘密放入镜像、源码、配置模板或客户端。
2. 构建并运行 Axum（server/）。TLS 直配 TLS_CERT/TLS_KEY；也可将 Axum 绑定回环地址，由 Caddy `--profile https` 终止 HTTPS/WSS。
3. 根目录运行 `docker compose -f server/deploy/docker-compose.yml --profile https up -d` 前设置 TURN_HOST、TURN_REALM、TURN_SHARED_SECRET、TURN_CERT_DIR、PUBLIC_DOMAIN、ACME_EMAIL。域名需指向 VPS；TURN 域名不可经普通 HTTP CDN 代理。
4. 本地仅限 localhost 测试时显式设置 ALLOW_INSECURE_DEV=true；服务启动会警告。生产必须通过 HTTPS/WSS。

- `PRIVATE_DOMAIN:443/房间号` 不是有效连接地址。请打开 Web 页面（默认 HTTPS/WSS 443），再输入/分享房间号与邀请 token；Android 中填写信令服务器域名或 IP:端口，并单独输入房间号与 token。

端口 / 防火墙
- 443/TCP：Caddy HTTPS/WSS（或自定义 Axum TLS 端口）。
- 3478/UDP：TURN/UDP；可选 3478/TCP TURN/TCP。
- 5349/TCP：TURN/TLS（证书需要匹配 TURN 主机名）。
- 部署在 NAT 后须设置 coturn `TURN_EXTERNAL_IP`（公网地址；多网卡/NAT 按 coturn `external-ip` 格式设置），否则 relay 候选可能不可达；公网直连宿主机才可留空。
- 49152–65535/UDP：coturn Relay 分配端口段；需在主机防火墙和云安全组同时开放。
- Axum 容器内部8080不应直接暴露公网。实际端口和 Relay 范围以部署配置为准。

安全模型

房间 ID 为 CSPRNG 128-bit 随机值；房间 token 独立 CSPRNG 256-bit，不能从 ID 派生。创建人必须安全分享邀请（Web 邀请链接把 room+token 放在 URL fragment，不进服务器日志；Android 复制房间号+令牌）；不得只分享房间 ID。加入者凭邀请 token 加入，无 token 或错 token 分别返回 409/401。临时用户名格式为 expiry:user-id，credential 是 HMAC-SHA1(shared secret) Base64，默认 TTL 3600 秒。服务端 constant-time 比较 token，限制房间人数 2、HTTP 创建/加入限流、空房间回收。客户端在 PeerConnection 创建前获取凭证并设置 relay-only；运行时应核对选中的 local/remote candidate type 都是 relay。

无 TURN shared secret 的长期静态账号；coturn 配置拒绝回环、私网、链路本地和多播目标。媒体是客户端之间的 DTLS-SRTP，不是应用层 E2EE（信令与元数据仍由服务端处理）。

验证与未验项

- `cd server && cargo test`、`cd web && npm ci && npm run build`、`cd android && ./gradlew :app:testDebugUnitTest :app:assembleDebug`。
- CI APK 仅为 debug variant 的测试/试用构建，不是正式签名 release；发布包名显式带 `debug`，不得用于生产分发。
- 信令 E2E：`sh server/scripts/e2e.sh`（建房/邀请加入/拒绝无 token 与错 token/TURN 凭证 HMAC/双 WS offer-answer-ice-state 转发/第三人拒绝）。
- TURN 中继 E2E：起 coturn 后 `python3 server/scripts/turn_e2e.py <host> <port> <username> <credential> <realm>`，双分配 + ChannelBind + 双向 ChannelData。
- CI（.github/workflows/ci.yml）跑 server/web/android；v* release 的 APK 明确标为 debug/unsigned/not-for-production，不是正式签名包。
- 本轮未声称真机、VPS、公网防火墙、证书续期、媒体音视频质量已验证。
- Android 产品层蓝牙/听筒路由、CallStyle/Telecom、来电链、PiP 与网络切换恢复未实施；需真机测量。
- 不保证已适配所有浏览器/Android WebRTC SDK；更新依赖后应完成 Android↔Web 真机矩阵测试。
- 服务端房间存储为进程内存，重启后房间失效；多实例部署需要共享状态/黏性路由设计。

详见 server/deploy/README.md 与 Android 调研报告中的产品验收清单。
