# code46：采集消费者/账本归因和迟到UI故障隔离

code45实测失败原件保留：pr192-voice-a15.zip / pr192-a15-scope-detail.json，APK d9d796…，物理scope activity1/transport3/capture8。已知POST_READ/CAPTURE_CLOCK、native返回3906240样本/26577次调用、upload0、sealed6/input0、clock_reason/predicate均NONE。现有追溯没有端口类型或独立ERROR_CHAIN/SITE，不能证明现场是RecoveryHandoff，也不能把逻辑transport4与物理transport3不同判作旧owner：正常恢复本来保留录音器并更换逻辑连接。

## 可证明的源缺陷

旧Capture在while顶部先client.check，之后才改stage/step。若上一轮read=0，在POST_READ睡眠后continue，下次消费者异常沿用旧clock标签。普通ClientCapturePort.check无操作；RecoveryHandoff.check会在取消/权限/时序/连接deadline/PCM-age/consumer拒绝时抛出。实际POST_READ还可能是ledger.read/sampleTime的普通require/checkNotNull或零读sleep中断；真正CaptureClockFailure才有闭合clock_reason，不能由stage名字猜硬件时钟。

回归用未改的旧Capture类，构造160样本partial读取和零读，得到3906240/26577、upload0、sealed6/input0的同一元组，再取消消费者。旧类确实误标CLOCK/POST_READ；新类记CONSUMER/CONSUMER_CHECK、RECOVERY/CANCELLED。该反例证明归因缺陷，不证明现场消费者身份或取消首因。

Recovery failure在owner撤销后原来无条件排队UI故障。新实现缓存当时逻辑transport/capture、grant引用和page，UI执行前重查；正常旧物理scope3/8＋当前逻辑4/8仍受理，变为5/9、管理/page/grant/焦点变化则退休旧回调。保持原即时撤销与物理释放流程，不靠忽略当前采集错误消除FAULT。

## 新固定诊断

while的allowed准入先标CAPTURE_CONSUMER/PERMISSION_CHECK；在client.check前设置CAPTURE_CONSUMER/CONSUMER_CHECK；零读睡眠单列CAPTURE_READ/ZERO_READ_WAIT，线程中断用固定THREAD_INTERRUPTED类别。CAPTURE_FAILURE原保留行内增加端口DIRECT/RECOVERY/UNKNOWN、consumer状态/拒绝原因、异常类别/固定源码站点、ledger累计读取、prefix游标、最后返回计数、positive/zero调用计数，以及观察时当前逻辑transport/capture。实际物理scope仍不变。

独立runtimeError也能识别固定SITE_HANDOFF/LEDGER/PREFIX/BRIDGE/MODEL/CAPTURE；不记录类名、message、stack正文、音频、识别结果、token或端点。新增字段不新增循环日志、不扩大256行/15分钟预算。观察字段不授予恢复权限，UI仍作实时归属重查。

## 边界与验证

精确累计值在受控native/时间端口上加速，真实production Capture/ledger/KWS接口运行，无实机或provider。覆盖零读后拒绝、高累计partial+zero、已退休消费者释放后新物理录音代次运行；ProcessRecorders仍要求单owner全部释放。延迟UI队列覆盖新录音、同物理旧transport、grant/page/失焦变化。

所有原时钟新鲜度100ms、相位/速率、原生连续性、输入容量、2500ms/48000 handoff界限均不改。未给未知消费者/真实时钟故障新签恢复grant、不自动重连或重传；可恢复的生命周期/已批准service错误仍沿原确认释放后流程。此包修复误标与迟到UI窗口，现场采集首因仍OPEN，不能把离线反例说成真机根因修复。

code46延续noPIN、isolated settings、设备身份、既有private preset/签名与code45供给观测；发布仍按已验证APK/identity整目录fsync+rename，不覆盖旧候选。
