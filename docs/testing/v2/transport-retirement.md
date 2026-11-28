# R11：服务退役与未完成轮次的边界

本变更针对前台已验证 READY 的当前 WSS 断开后永久 FAULT/停麦，需要重开应用的缺陷。只有当前 socket 的 GOING_AWAY/SERVICE_RESTART 或无 HTTP/TLS/协议拒绝的 IO 断开可签发退役票据。旧代际先失效；既有 Activity 全部 native/model/capture/worker/stop-task/lease 释放证明仍是重新进入本地待唤醒的必要条件。下一真实 KWS 才一次连接，不缓存/上传断网新话，不重传旧请求。

这不是 R11 全部完成：

- 空闲断开：自动释放后本地待唤醒，无需成人重开；下一唤醒建立新会话。
- 已接受输入、尚在总预算内：本补丁安全终止旧轮次，不会自动续传。R11 原轮次有界自动恢复仍未实现，不能以新唤醒成功替代验收。
- 播放中断：保留已发真实 head ACK 的事实，不补发完成 ACK，不播放旧队列。跨新连接恢复短句需要服务器可验证的续接/去重与已播边界；当前协议没有跨连接恢复票据，不能猜测已播内容、重复 provider 请求或整段重播。
- 失败提示沿用已批准的一次固定本地服务故障 cue；只有完整释放和前台/权限/路由准入后播放，不计有效回答/P12，不续旧15s/600s。资源释放失败不播放。

身份/HTTP拒绝、TLS校验失败、协议/策略close、额度/安全、时钟/释放失败仍闭锁。前台返回仅生成新本地代际，不恢复旧请求；没有网络自动重试循环。

测试使用生产 VoiceClient、Capture、Playback 和真实 loopback TLS；Android/native/KWS 为受控平台端口，不是实机硬件验收。保留修改前 EOF 导致释放后无新连接的负控和正常close未被消费的超时证据。

## 离线验证与范围

`RECOVERY_CASES=transport_restart,transport_eof,transport_policy,transport_handshake,timeout_idle,unscoped`：真实 TLS 六场景通过。前两项完整释放旧 recorder/Track 后，真实 Capture 控制端口发现下一 KWS，单次连接/import/reply/head；后四项不签恢复资格。

`RECOVERY_CASES=transport_input,transport_playing,success,timeout_slow,auth,quota,safety,live_rewake`：八场景通过。进行中输入和播放中断后只验证**下一新唤醒**的回复，不将其算旧轮次自动恢复。播放对照已发第一包真实 head ACK，但旧连接不发 reply_end，不补完整回复；新连接只处理新 Capture/KWS 输入。live_rewake 仍三次 wake/head/reply、一次 import/connect。慢连接仍按原 wake+2500ms 拒绝并清空 PCM。认证/额度/安全不放开。

新增 `TransportRetirementTest` 三项与既有 Recovery/RetryGate/SessionTermination 定向 Android JVM 回归；正常 Android V2 编译用于覆盖 Activity 接线。构造、权限与旧 socket 身份、HTTP/TLS/协议拒绝、深/循环 cause 的无恢复资格由固定工厂测试覆盖。实际硬件释放/路由与儿童声音不在 host 测试证明范围。

全部执行须经 `scripts/with-build-lock env ANDROID_JAR=<现有平台jar> RECOVERY_CASES=... python3 scripts/test-v2-recovery-tls.py`。

保留旧故障负控可复跑：`RECOVERY_TRANSPORT_BASELINE=1 RECOVERY_CASES=transport_before`。该模式固定读取 commit `01299adfff707098e2a848c37147c7095a71b064` 的原 VoiceClient，仅去除 driver 中原版本没有的 callback 接线；断言旧 EOF 释放后零新连接/零 head，不改变原产品类。默认场景不包括这个旧实现专用负控。

预算到期负例 `transport_expired` 使用真实原15秒 response deadline，不注入更晚起点、不重置时钟。应先经 INPUT_RESPONSE_DEADLINE 故障释放，不能取得 transport 退役资格或新连接；没有额外延迟提示定时器，提示只沿一次故障 episode 的既有准入路径。

初次源码评审 bb4b062 未构建 APK；root 后续批准基于相同行为准备 code43 私有候选，用于受控中断复测。code42 canonical 制品原样保留，code43 只更新严格版本 pin/库存，不放松发行校验。R11 原轮次预算内续接、短句恢复和实机服务重启恢复仍 OPEN，交 root 独立评审，不能凭本地待唤醒测试关闭这些验收项。
