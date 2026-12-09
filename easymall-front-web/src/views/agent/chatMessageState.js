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
  if (event.protocolVersion != null) return applySequencedEvent(message, event)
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

function applySequencedEvent(message, event) {
  const { protocolVersion, sequence, eventType, payload } = event
  const previous = message.lastSequence ?? 0
  if (protocolVersion !== 1 || !Number.isSafeInteger(sequence) || sequence <= previous || !payload) return false
  if (['COMPLETED', 'FAILED', 'CANCELLED'].includes(eventType)) {
    const status = Number(event.status)
    if (event.status == null || !({
      COMPLETED: [ChatStatus.COMPLETE], FAILED: [ChatStatus.FAILED, ChatStatus.TIMED_OUT], CANCELLED: [ChatStatus.CANCELLED],
    })[eventType].includes(status)) return false
    message.status = status
    message.assistantMessage = Array.isArray(payload.cards)
      ? JSON.stringify(payload.cards)
      : (payload.text ?? payload.action?.userMessage ?? '')
    message.bizType = payload.bizType ?? event.bizType ?? null
    message.errorCode = event.errorCode ?? null
    message.traceId = event.traceId ?? message.traceId
    message.needsSnapshot = false
  } else {
    if (!['ACCEPTED', 'STAGE_CHANGED', 'TEXT_DELTA', 'BUSINESS_CARD'].includes(eventType)) return false
    if (sequence !== previous + 1) message.needsSnapshot = true
    if (eventType === 'STAGE_CHANGED') message.phase = payload.phase
    if (eventType === 'TEXT_DELTA' && !message.needsSnapshot && typeof payload.text === 'string') {
      message.assistantMessage = (message.assistantMessage ?? '') + payload.text
    }
    if (eventType === 'BUSINESS_CARD' && Array.isArray(payload.cards)) {
      message.bizType = payload.bizType
      message.assistantMessage = JSON.stringify(payload.cards)
    }
  }
  message.lastSequence = sequence
  return true
}
