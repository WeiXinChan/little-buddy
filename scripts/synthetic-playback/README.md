仅显式syntheticRun调用启用；普通全量instrumentation默认Assumption跳过，不能算此专用校准通过。

专用合成播放回归；不录环境声音，不调用ASR/TTS/云，不启动VoiceActivity，不改发布播放器。

测试同一路径：固定非重复短整型PCM→真实Playback.enqueue/tick→RecordingPort→真实AndroidTrack.write→AudioTrack.WRITE_NON_BLOCKING。包装端口只在本测试中限幅单次offer，真实返回接受数决定生产泵的重试偏移；正常模式保留原数组/offset传递。接受的每段实际字节计算摘要，独立Python参考复核每次packet/offset/累计帧/摘要，拒绝请求数冒充实际接受数。临时新AudioTrack音量0、速率100，不改系统或家长保存音量，不测试外放听感。测试端口复制/摘要/采样本身有开销，观察到的时间行为属于此专用探针，不直接归因日常产品。

六个串行对照：normal、short_write（每次最多120帧）、reordered_pcm（两个960帧块互换）、missing_frames（删除480帧）、interior_supply_gap（中段暂停生产300ms）、natural_tail（完整内容确认后保留轨250ms）。正常/短写/延迟/尾部必须摘要一致；错序和漏帧即使head/ACK正常也须检出。所有帧/摘要/时钟来自合成输入，禁止替换为家庭语音。

Linux离线检查（同现有heavy.lock串行，别绕锁）：
scripts/with-build-lock python3 scripts/test-synthetic-playback.py
python3 -m unittest discover -s scripts/synthetic-playback -p 'test_*.py' -v

只构建androidTest APK；与当前修复集成时只拣入androidTest和scripts测试文件，生产文件不得被此分支替换：
./gradlew --offline --no-daemon --max-workers=1 -Pv2Test --init-script scripts/synthetic-playback/test-assets.init.gradle :app:assembleV2DebugAndroidTest
初始化脚本在AGP生成variant前排除androidTest全部录音assets，绝不修改main assets。默认打包会带旧wake录音，本探针必须使用无assets版本；freeze_bundle及USB入口都强制拒绝带assets的测试APK。
python3 scripts/synthetic-playback/freeze_bundle.py --test-apk app/build/outputs/apk/androidTest/v2Debug/app-v2Debug-androidTest.apk --build-tools EXISTING_SDK/build-tools/35.0.0 --out NEW_DELIVERY

已交付的NEW_DELIVERY直接含同签测试APK、收据和工具。无需生成/安装另一份主应用，不需要Mac麦克风授权。复用当前排期的Mac采样器配置文件（preflight_path/sha/working_directory）；只调用其中sample(sh,pid)，不调用state/mic/read_events或音频采集。执行前核验manifest及build-receipt，实际目标固定为PR214 d83a6b5e APK SHA 3b79027f0997bb8b9e93f070e4ce29177b15c8f37c91c202c927b52a55c8986f，若目标升级需独立重核源契约并再冻结，不手改摘要。

Mac在现有采样器working_directory中，等待当前600秒手机试验结束、同设备互斥释放后，执行一次（无自动重试）：
python3 /ABS/NEW_DELIVERY/run_usb.py --enable --serial SERIAL --run UNIQUE_SYNTH_RUN --target-apk /ABS/ACTUAL_214_code46.apk --test-apk /ABS/NEW_DELIVERY/synthetic-playback-androidTest.apk --apksigner /ABS/SDK/build-tools/35.0.0/apksigner --aapt /ABS/SDK/build-tools/35.0.0/aapt --mac-port /ABS/EXISTING_MAC_PORT.json --device-lock /ABS/EXISTING_DEVICE_LOCK --out /ABS/NEW_RESULT
默认无--enable时不碰设备。入口核对目标实际APK/七个生产文件库存、测试APK摘要/同签/目标包/无assets、手机实装APK SHA；只装测试包。不覆盖已存在的.test包，不清数据或修改网络/权限。instrumentation会使用目标应用进程，故不能并发跑待机/交互；不会自动恢复或重新启动应用来掩盖失败。正常finally只移除本次装入的测试包；150秒超时明确FAIL并force-stop本测试目标清理，不算原生释放成功。主应用与配置保留，结束后的界面/进程由原排期负责人接续。

ack_head只来自本地PlaybackAck回调，未接服务器，不称服务端已提交ACK。

取证：rows.json包含同run/case、实际write前后BOOT、packet/offset/请求与真实接受帧/摘要、head/ACK、native owner和完整生命周期；audio-flinger.jsonl复用PID/start前后双读、有界采样，仅留数字字段，无原始dumpsys。跨case采样降为unknown，不把旧轨重标新case；OS track与app native serial不硬猜同一ID。receipt.json给尝试/未跑分母、强制清理、缺项、总wall/测试时长及原始首失败。仅保存本专用测试instrument输出，绝不读logcat或家庭会话。

中段欠载须有同轨valid计数增量、previousHead>0且headAfter<最终内容帧数；尾部head达到内容末尾或窗口跨尾须单列，不从最终计数反推中段。无有效中段增量时interior_supply_gap返回UNKNOWN而非“未欠载”；缺AF样本也UNKNOWN。最多20Hz、4个增量事件的生产采样不是全覆盖。测试只有数字链路/故障对照结论，不能证明扬声器无滋啦、真机A36/P14或音质验收通过。
