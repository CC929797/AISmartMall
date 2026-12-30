# WebSocket 先于 HTTP 到达时，页面该信谁

[首页](../../../README.md) · [会话执行协议](../verification/14-ai-conversation.md) · [前端竞态测试](https://github.com/CC929797/AISmartMall/blob/master/tests/chat-execution.test.mjs)

## 一次发送，两个到达顺序

用户点击发送后，页面先放入一个占位项。服务端保存消息并提交事务，然后开始执行。如果业务很快返回商品卡，浏览器可能先收到 WebSocket 的完成事件，之后才收到 HTTP 的受理回包。按到达时间覆盖对象，已经显示的结果就会退回「正在回答」。如果丢弃找不到消息号的事件，页面又可能一直等待。

| 时序 | 应用如何处理 |
|---|---|
| 浏览器发送请求 R | 用会话号和 `clientRequestId` 创建待受理项。网络重试沿用 R |
| 服务端受理消息 M | 在本人会话内锁定活动槽、写入消息，并在提交后启动生成。相同请求返回原 M |
| 完成事件先到 | 按请求号认领占位项，绑定 M，渲染完整终态 |
| 迟到的 HTTP 回包或重复事件到达 | 合并已知标识，保留终态。已处理的序号不会再次追加 |
| 连接中断或序号跳跃 | 标记缺口，避免拼接残缺文本。重连后取消息快照，或用携带完整结果的终态恢复 |

## 为什么不用一个正在发送的布尔值

一个布尔值分不清「原会话的旧消息结束」和「新会话的当前请求结束」，也分不清请求没有送达与响应丢失。项目给不同问题分配了不同标识。

- `conversationId` 限定消息所在会话，切换后不应用旧会话回调。
- `clientRequestId` 关联浏览器占位项与服务端受理记录。HTTP 和推送都丢失时，可以按它补查。
- `messageId` 关联持久化状态。服务端释放活动槽时核对具体消息，旧回调不能清空新任务。
- `sequence` 是单条消息内的事件顺序。终态是恢复点，不能依赖每个分片都被浏览器收到。

延迟一段时间再处理推送只能改变问题出现的概率。持久化快照增加了状态存储和补查请求，但能覆盖整页刷新、断线以及回包永久丢失。

## 验证和边界

[浏览器用例](https://github.com/CC929797/AISmartMall/blob/master/tests/shopping.e2e.mjs)故意在 HTTP 回包前推送坏 JSON 和两份相同的完成事件，检查只出现一张商品卡。第二条消息期间主动断开连接，要求重新取票、连接总数为 2、补查目标消息恰好 1 次。单测还覆盖切换会话、缺失分片和原请求号恢复。

这些测试验证用户看到的最终状态一致。网络仍可丢包或重复投递，断线期间的每个中间字都能重放并非项目承诺。

[状态合并](https://github.com/CC929797/AISmartMall/blob/master/easymall-front-web/src/views/agent/chatMessageState.js) · [列表与补查](https://github.com/CC929797/AISmartMall/blob/master/easymall-front-web/src/views/agent/ChatList.vue) · [服务端受理](../../easymall-web/src/main/java/com/easymall/service/AiConversationService.java) · [终态提交](../../easymall-web/src/main/java/com/easymall/service/AiExecutionService.java)
