export const ChatStatus = Object.freeze({
  CANCELLED: 0,
  RUNNING: 1,
  COMPLETE: 2,
  FAILED: 3,
  TIMED_OUT: 4,
})

export const messageKey = (id) => String(id)

export function isTerminalStatus(status) {
  return status != null && [ChatStatus.CANCELLED, ChatStatus.COMPLETE, ChatStatus.FAILED, ChatStatus.TIMED_OUT]
    .includes(Number(status))
}

export function applyChatEvent(message, event) {
  if (messageKey(message.messageId) !== messageKey(event.messageId) || isTerminalStatus(message.status)) {
    return false
  }
  if (event.outPutType === 0) {
    message.assistantMessage = (message.assistantMessage ?? '') + (event.assistantMessage ?? '')
    return true
  }
  if (event.outPutType !== 1 && event.outPutType !== 2) return false
  const status = event.status ?? (event.outPutType === 1 ? ChatStatus.COMPLETE : ChatStatus.FAILED)
  if (!isTerminalStatus(status)) return false
  message.status = status
  message.errorCode = event.errorCode ?? null
  message.traceId = event.traceId ?? message.traceId
  message.bizType = event.bizType ?? null
  if (event.status != null || event.bizType || Number(status) !== ChatStatus.COMPLETE) {
    message.assistantMessage = event.assistantMessage
      ?? (Number(status) === ChatStatus.COMPLETE ? message.assistantMessage : '')
  }
  return true
}
