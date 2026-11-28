# code42：恢复导入后继续唤醒

code41 的 RecoveryHandoff 只实现初次LOCAL/CONNECTING唤醒，IMPORTING转LIVE后仍被Capture持有。Capture在client.idleSerial变化时真实KWS rearm，但Handoff的stageWake/wake未转发LIVE唤醒。这是源码可复现缺陷，与问候自听/AEC/provider SERVER_VOICE原因分开。

修复保留初次状态机，只在LIVE增加一个有界的两阶段wake票据。capture worker记录真实WakeBoundary、同一client实例和当时idleSerial；owner仅消费匹配且未撤销的票据，传原BOOT/tail/observed/relative坐标给VoiceClient.wake。保存一个已转发边界/idleSerial去重，旧/重复/被新idle取代的事件不能恢复旧wake。取消清票据；owner调用前复查原allowed/admission，调用consumer时不持handoff锁，VoiceClient继续执行其active/permission与原响应期限规则。不能以now替代捕获时间。

LIVE不重回CONNECTING/IMPORTING，不重新连接、begin/end import或重放首批PCM；沿同一真实录音器、模型、stream-rearm坐标和transport owner。原2500ms READY、48000samples/3s handoff、捕获新鲜度/相位/速率、15s响应、600s会话、route/lease/cleanup/后台管理闭锁全部不变。无AEC/VAD/模型/播放/音量/设备身份/存储格式更改。

验证包括：原code41源负控；LOCAL→IMPORTING→LIVE→idle→第二/第三wake；worker stage不调用client；准确边界/idle代际、重复/迟到、取消/失焦、保留旧BOOT；生产Capture同物理录音器两次rearm不重建model/不重连/不重复导入。有限真实VoiceClient/TLS驱动用原可配置Waits的10001ms idle（仅测试）完成两个自然idle，不修改生产60s默认；对照两个新wake、三次真实Playback native head/reply及完整释放。这是受控native/KWS平台端口，不是新的ONNX或手机声学证据。

候选code42同原签名/私有preset/noPIN/反馈IV修复/播放FIFO，保留所有旧制品/失败。仅root安排一次精确身份核验后的覆盖安装。真机尚未复核前不称故障已实机解决；问候自听/AEC及provider根因/P12仍独立未证。
