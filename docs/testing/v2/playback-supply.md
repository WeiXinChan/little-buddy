# 有界播放供给诊断（code45）

本次只增加数值观测，不改变播放/录音/端点/插话策略、AudioTrack容量、240帧启动阈值、PlaybackParams调用次序、父设置、ACK、15秒预算或传输恢复。code44原APK与证据保留，不能将此诊断认作听感修复。

## 旧证据可证明什么

code44 source `40ec8873dbf10cb1c89ce8a7cb3213434b9183db` 的 `VoiceClient.receive(reply_end)` 在服务器收到完整播放确认后才调用 `Playback.completed`；后者检查真实head==written、队列空且非暂停，再调用 `AndroidTrack.contentEnded`。因此该计数采样晚于最后一次播放和ACK，包含发送ACK/接收reply_end的时间，不能等同“最后一帧刚好发声”的瞬间。

native_track2 的 play BOOT=264252583，content=264257848（126240帧），清理=264310856；native_track5 的 play=265016909，content=265019351（59040帧），清理=265079352。两者start/afterPlay=0、content/end=1，仅能确定增量在play至content采样区间，不能反推发生在句内。

既有完整数值包中 mixer419 有20次观测，最大head90112/126240，缺少尾部；mixer424/425非零underrun_frames都在最终head59040处，句内采样未见非零。采样间隔最高约480/673/589ms，native serial与mixer id缺少明确crosswalk。不能将离散样本未见故障当作完整排除。Mac相对t0/t1只在同一report内比较，不与BOOT或其他run直接相减。

Android官方将 [getUnderrunCount](https://developer.android.com/reference/android/media/AudioTrack#getUnderrunCount()) 定义为写缓冲区的累计欠载事件数，并描述潜在声音异常。它不是已听见杂音次数，也没有提供每次事件时间或“句内/自然尾部”分类。

## 新数值契约

沿用现有ClientPhase通道与进程15分钟/256行上限（48 phase、16 critical、32 operation等原分配不变）。每个真实native owner只保留上一标量快照，常规最多20Hz查询（内容确认/自然清理各额外一次），最多尝试发4条TRACK_SUPPLY增量事件；不记每帧日志、不建scope历史集合。TRACK_CONTENT_END在原有完成判据满足时立即发一次；TRACK_END/RELEASE携带最后摘要。全局预算可能丢弃事件，不能据无日志证明零欠载；observed_changes与increment_rows供检查截断，后者是尝试投递数。

供给快照用BOOT括住head-before / underrunCount / head-after三次getter，并记录：前次读取前BOOT/head1/written/queue-end、本次两个head、written、已收到queue-end、尚未交native的未来帧数、nativeBase、暂停状态、最近write起止/返回帧数以及zero/partial-write计数。计数不可用/回退、head越界或计时异常标为无效，不伪装成0。前次下界保存beforeBoot/head1，绝不保存afterBoot/head2作为下次事件的下界；首次seed的count已读完，故BOOT/head/written/queue-end下界均标-1。supply_lower_bound_known明确表示下界是否已知。增量事件覆盖的是[previous_sample_boot_ms, sample_after_boot_ms]与[previous_head, sample_head_after]，不能只用本次head-before作为事件下界。head为该native的局部坐标，written/queue-end为原流坐标；用nativeBase换算。主动取消/故障/重连不加forced查询，复用缓存区间及原终态计数，避免延迟释放。

若某次有效增量的head-after严格小于后续同native owner确认的最终content_head（加nativeBase换算），可以定位它早于该内容尾；仍不能仅凭该值证明具体听感或区分供应商晚供、owner调度和驱动消耗。若读取窗口跨越尾部或只在最终head发现增量，保持尾部兼容/不确定。queued-end只是已收到的内容，不是服务端未来总长度。

查询与日志均不能抛入业务流程；旧lease不能读取新native；关闭诊断或15分钟sink撤销后清除新sampler状态。预写、真实ACK及取消清零规则原样保留。

## 可控对照与策略取舍

测试运行真实production Playback/AndroidTrack，平台端口模拟24kHz、2400帧native FIFO和异步消耗。无真实音频、设备或云请求。自然排空+延迟100ms确认，与中途缺供+立即最终确认，均可得到content计数1；新增增量head区间才能区分。增加保留native60秒的对照：无句内缺供可复现完整0→1→1；在该控制端口中，中途缺供再保留尾部会变为0→1→2。这支持自然尾部是充分解释，但不能把控制端口的计数时机当作OPPO驱动事实。另覆盖partial/zero writes、读取窗口跨尾、计数回退/不可用、observer异常、sink撤销与4行上限。

对同一272ms供给缺口，比较原即时开始、离线候选等2包/4包后开始：首head分别10/110/590ms。四包方案在该已知合成时间线避免句内空供，但额外首音等待580ms；不能预测未知的下一次网络抖动，也不解决owner长期不调度。软件预排队和native容量不能混为一谈。取消仍必须立即撤销并按实际owner释放；模拟器的同tick释放不是手机插话P95证明。

这些候选仅存在于测试，未写入生产策略。必须先取得真实增量时序、补给/调度和听感证据，才另评估自适应缓冲；不靠延后计时起点美化P12。


## 发布完整性

旧候选保持原样，新的APK/identity及验证日志先写0700隐藏staging目录、各文件0600。全部哈希与签名/库存/资源核验完成后，fsync文件和目录，再同文件系统rename整个目录到唯一final路径；Mac只使用final目录，不能读取staging或旧候选。APK与identity不分别覆盖发布。
