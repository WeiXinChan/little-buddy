# Android 原轮续接与插话等待终态

本候选整合主线 PR183、184、185，不改变 V1、模型、采音时钟、15 秒响应预算或 600 秒会话期限。code43 仅为空闲断线基线，不能证明原轮续接；本候选 code44 的手机结果待独立验收。

## 原轮续接

复用后端 offer2/resume2。只受理已认证、已协商当前 scope 的 probe 或 bound 检查点，内存保存一次性 ticket，绝不记录其内容。断开时冻结实际 native head，只有它等于已发 ACK 边界才允许提交；先确认旧 Track、socket、SSH 释放，再用新传输对象续接同请求。接收方仍必须核实服务器已接收该 ACK。未知 ACK、陈旧 scope、权限/管理拒绝、TLS/认证错误和释放失败均不获续接权。

续接保持原 BOOT 截止和服务端 TTL，不补发旧 PCM、不重复 provider 请求；已核音频从原 head 之后继续，ACK 使用原全局帧位置。共享一次尝试，第二次断线失败关闭。endpoint/decision/open 的不确定收发窗口不续接，不能把未支持窗口记作通过。前台空闲恢复和原轮恢复分别验证。

## 插话未说完的期限

真实手机有 head=13312/59040、残留1376帧、末有声后约15秒故障；旧日志不能确认现场具体 endpoint 决策。本候选以实际 VoiceClient/Playback/TLS、受控 BOOT 复现 INCOMPLETE 分支，保留原期限。只有已受理 INCOMPLETE、同 session/turn/epoch/revision、无新正常播放、权限有效的过期，才能签一次本地待唤醒恢复票据。释放和 capture 故障不被该路径吞掉，不恢复暂停音频或假记有效回复。

pump、迟到 endpoint、迟到 unknown 共用 typed expiry 处理。陈旧 epoch/revision/session 被忽略；已受理决定之后 server turn 改变不得取得旧决定的恢复权。真实协议错误仍失败。继续说话走原新 revision，不强制 seal、不延长旧预算。

## 播放诊断

每条 native Track 用进程内数字编号关联开播前、play后、内容真实播完、cleanup前和release前快照，记录原生 underrunCount、写入/播放帧、结束枚举和有效标记。内容结束与清理之间的空闲尾部不得混算成播放中欠载。读取失败标 -1，不能伪称0；诊断异常不能阻断释放。无 PCM、文本、地址、票据或任意异常正文。

控制端应保留 CLIENT_PHASE 的 TRACK_PLAY/TRACK_END/TRACK_RELEASE 和 INPUT_PROBE/ENDPOINT_DECISION/INPUT_DEADLINE/INPUT_WAIT_EXPIRED、RESUME_* 固定事件。沿用256行/15分钟上限；预算耗尽不等于事件不存在。

## 验证边界

实际生产客户端搭配固定 PR184 backend fixture，零真实 provider/手机调用，覆盖已接收输入、已播边界、ACK丢失、权限、错误scope、截止、释放失败和二次断开。受控 native 平台端口不能证明真实 Android 驱动性能、听感、童声、P12 或现场 provider 根因；这些仍 OPEN。原失败日志不覆盖。
