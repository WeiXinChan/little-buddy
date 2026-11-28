R11 v1 Android 对接：两次连接均为同一设备 Bearer 的 WSS /v2/voice。首连 opt-in header X-R11: offer。只在已有请求的 bound 中增加 r11_ticket（不透明字符串，禁止记录）和 r11_wait_ms（剩余毫秒，取本地原截止更早者）；audio 增加 r11_sentence_end 布尔，标志短句末包，不是 ACK。老服务不发票即不可续。

仅意外传输中断、同一原请求仍有预算、旧 recorder/track 已释放并确认且无新输入/策略取消时，最多一次重连，header X-R11: resume；首帧 JSON 为 {v:2,type:"resume",ticket,session,turn,epoch,revision,stream,head,released:true}。数字整数，head 为原流已真实播放的累计帧；只接受 head=0 或双方一致的完整短句边界。服务返回 {v:2,type:"resumed",session,turn,epoch,revision,stream,head,next_seq,next_ack_seq}。保留原 bound.identity/player 和逻辑坐标，新 native track 从零建、本地原点偏移=head；ACK 仍来自真实播放头。无需重发 scope/wake/input/probe/seal/bind，无补传录音。未获 resumed 禁止播放和发 ACK。验证失败/不确定 ACK/超限统一关闭，不循环，本地提示最多一次。若锁屏、焦点/路由变更、管理、取消或旧资源释放不确定，销毁票、禁发 resume、忽略迟到响应。服务不接收离线新话，不重调供应商。code43 不支持本协议。服务默认关闭。

字段冻结。bound/audio 是现有帧的可选扩展；resumed 不含新 identity/player，也不是可播 ACK。next_seq 仅用于同 epoch 的下一普通帧；按原协议进入新 epoch 的 stop 从 0 开始。next_ack_seq 是 identity.sequence 的下一个值。resumed 验证失败或无此帧即拒绝，不存在 JSON rejected 控制事件。header 不含 ticket，ticket 只在加密消息中传递，不能写入 URL/日志。设备凭据仍由当前 V2 单设备部署校验，两次连接须有相同认证。客户端需用最早的本地原截止、服务端剩余时间和现有重连上限；不能根据 resumed 重新计时。

能力边界：已 bound 的公开语音请求；仅有图片能力声明不妨碍普通语音，但不可恢复有进行中或已产生不可逆视觉副作用的回合。未 bound 的采集/识别不续传。进程死亡、离线新话、丢 ACK、播放半句、无法证明旧轨已释放、主动关闭均不续接。每个原请求唯一票、内存态、无轮询；重发 resume 不创建会话。两个 transport 不能同时发布。服务端 detached 不做后台录音缓存，沿用同一生成协程和 TTS 上下文，在原有有界 PCM lookahead/发送前等待，不从原文重合成。协议指向 R11、A18/A19，暂不宣称真机声学验收。
