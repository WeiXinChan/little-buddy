## 部分出音后 SERVER_VOICE 的短窗核对

适用源码 b5ec2319。由 root 为固定合成请求安排一次故障窗口。已有 `--observe-failures` 从进程启动计 900 秒、最多 4 个 peer、每 peer 4 条、总计 16 条。先核实当前进程和窗口余量，仅对同 peer/turn/epoch/revision 归因。手机只回传同机相对时间、播放头是否推进、首末包与失败类别；服务端只取 bounded_failure 的归属数字和 stage/kind/contract/detail。无需录音、转写、候选正文、异常消息或请求 ID。窗口无记录可由未启用、未收录、隔离等造成。

- 整答质量及普通 FACTS/输入提交先于本轮 PCM。必须核实前面听到的内容属于同一次输出。常规多句计划在句间审核，第二段 quality=false 可在第一句已 ACK 后发 voice；新开猜谜的多句预审例外。固定动物卡命中时只有一个合成段，省去模型规划与复审。
- synthesis 是粗粒度阶段。已有 trace 仅供显式包裹的隔离回放。tts_open(2) 后没有 tts_ready(2) 指第二段进入资源失败；首 PCM 后未到 tts_eof 可指迭代失败；已到 eof 未到 released 且 quarantine/1011 符合退出失败。音频发送前触发的记忆压缩错误也可落在 synthesis，检查 compact_start/end。单靠线上 synthesis 无法确定供应商子阶段。
- ACK 以服务端 accepted head 为界；effective_ack 可早于完整句提交。对照有/无 ACK 的同一注入，记录已发包数、是否有效 ACK、已提交句数。普通进度预算耗尽应核对 timeout；资源隔离由 monitor 发不携恢复 scope 的 voice 并关闭 1011，此分支没有 bounded_failure 行。
- 隔离复跑 `scripts/with-build-lock python3 -B -m unittest tests.v2.test_partial_voice_failure tests.v2.test_failure_observer`。前者使用生产 VoicePeer 和协议 ACK 入口、受控内存传输；后者含认证回环 TLS。注入用来证明路径可达，现场结论需同轮证据。
