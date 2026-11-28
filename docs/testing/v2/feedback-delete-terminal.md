# 反馈删除终态

已收到 `allCopiesDeleted=true` 的 DELETED 条目不能在离线维护时降为 DELETE_FAILED。原 drain 选择所有 withdrawn 条目，未排除已确认删除；重启仍复选。同一记录的并发 drain 也会重复请求，迟到结果可能互相覆盖。

本改动只在生产 FeedbackCore 维持终态与在途占用：

- 选择、调用前、回执发布及失败发布均排除 DELETED；同 id 在途删除占用在 core 锁内申请，provider IO 在锁外执行，finally 释放占用。最多64个在途键，不持久化线程票据。
- 重复授权撤回和迟到上传回执不能把 DELETED 改回待删除。原授权门、删除时间及保留上限不变。
- false 回执仍为 DELETING，网络失败仍为 DELETE_FAILED，两者继续按原键重试；只有真正 true 回执可成为 DELETED。持久化失败仍按原逻辑隔离，不伪报成功。
- 不改存储 schema、alias、密钥或用户材料；schema1/2/3 已确认删除墓碑均可读，维护不重新请求。过去已丢失成功状态的 DELETE_FAILED 不能凭猜测恢复 DELETED，仍需真实回执。

固定六项反例：确认删除后离线/重启、并发重复 drain、false 回执后重开重试、失败后成功终态、重复撤回、三代旧格式。原 c37636d9 实现为6项中5失败；输入与断言原样保留。修后六项及既有 Core 回归（含新增迟到上传成功回执）共41项通过。

运行：`scripts/with-build-lock python3 scripts/test-feedback-deletion-terminal.py`。

旧实现复跑：先用 `git show c37636d9f26fc7432738c757c9b7251efbde5232:app/src/main/java/com/littlebuddy/v2/feedback/FeedbackCore.kt` 保存到工作目录外部基线文件，再运行 `scripts/with-build-lock env FEEDBACK_TERMINAL_ONLY=1 FEEDBACK_CORE_SOURCE=<基线文件> python3 scripts/test-feedback-deletion-terminal.py`。预期非零退出，6项5失败；不能将此预期旧失败算新产品回归失败或删除原日志。

测试使用生产 Core/Vault、JCE加密和临时文件、受控 provider 与并发线程，不是手机/AndroidKeystore 验收。此独立小PR不构建新APK，不改 code43/PR182 的已冻结制品或 R11 范围。
