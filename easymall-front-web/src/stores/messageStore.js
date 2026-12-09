import { shallowRef } from 'vue'
import { defineStore } from 'pinia'

export const useMessageStore = defineStore('messgeStore', () => {


    const message = shallowRef();

    const onMessage = (_message) => {
        message.value = _message;
    }

    const reset = () => { message.value = undefined }

    return { message, onMessage, reset }
})
