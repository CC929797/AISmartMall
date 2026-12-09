import { ref } from 'vue'
import { useMessageStore } from '@/stores/messageStore'
import request from '@/utils/Request.js'

let worker = null;
let activeToken = '';
let activeMessageStore;
let ticketRequest;
export const connectionState = ref({ status: 'closed', retryCount: 0, delay: 0 });
const setState = (status, detail = {}) => {
    connectionState.value = { status, retryCount: 0, delay: 0, ...detail };
};

const closeWebSocket = () => {
    const oldWorker = worker;
    worker = null;
    activeToken = '';
    ticketRequest?.abort();
    ticketRequest = null;
    activeMessageStore?.reset();
    activeMessageStore = null;
    if (oldWorker) {
        oldWorker.onmessage = oldWorker.onerror = null;
        // terminate 确保退出后不再运行重试、心跳或迟到消息回调。
        try { oldWorker.postMessage({ type: 'close' }); } catch { /* Worker 可能已退出。 */ }
        oldWorker.terminate();
    }
    setState('closed');
};

const initWs = ({ force = false } = {}) => {
    const token = localStorage.getItem('token');
    if (!token) { closeWebSocket(); return false; }
    if (worker && token === activeToken && !force) return true;
    closeWebSocket();
    const configuredUrl = import.meta.env.VITE_WS;
    let baseUrl;
    try {
        const url = /^wss?:\/\//.test(configuredUrl)
            ? new URL(configuredUrl)
            : new URL(configuredUrl || '/ws/', globalThis.location.href);
        if (url.protocol === 'https:') url.protocol = 'wss:';
        if (url.protocol === 'http:') url.protocol = 'ws:';
        if (!['ws:', 'wss:'].includes(url.protocol)) throw new Error('WebSocket URL');
        url.search = '';
        baseUrl = url.href;
    } catch {
        setState('failed');
        return false;
    }
    const messageStore = useMessageStore();
    try {
        const current = new Worker(new URL('./websocket.worker.js', import.meta.url), { type: 'module' });
        worker = current;
        activeToken = token;
        activeMessageStore = messageStore;
        setState('connecting');
        const isCurrent = () => {
            if (worker !== current) return false;
            if (localStorage.getItem('token') !== token) { closeWebSocket(); return false; }
            return true;
        };
        current.onmessage = async ({ data: event }) => {
            if (!isCurrent() || !event) return;
            if (event.type === 'ticket-required') {
                ticketRequest?.abort();
                const controller = new AbortController();
                ticketRequest = controller;
                const result = await request({ url: '/agent/ws-ticket', showLoading: false,
                    showError: false, promptOnAuthFailure: false, signal: controller.signal });
                if (ticketRequest !== controller || !isCurrent()) return;
                ticketRequest = null;
                current.postMessage({ type: 'ticket', attemptId: event.attemptId, ticket: result?.data?.ticket });
            } else if (event.type === 'message') messageStore.onMessage(event.data);
            else if (['connecting', 'connected', 'reconnecting', 'failed', 'closed'].includes(event.type)) {
                setState(event.type, { retryCount: event.retryCount || 0, delay: event.delay || 0 });
            }
        };
        current.onerror = (event) => {
            if (!isCurrent()) return;
            // 浏览器错误对象可能包含 URL，不把它输出到控制台。
            event.preventDefault?.();
            closeWebSocket();
            setState('failed');
        };
        current.postMessage({ type: 'init', data: { wsUrl: baseUrl } });
        return true;
    } catch {
        closeWebSocket();
        setState('failed');
        return false;
    }
};

export { initWs, closeWebSocket };
