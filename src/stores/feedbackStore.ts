import { defineStore } from 'pinia';
import { ref } from 'vue';
import { FeedbackService, type FeedbackInput } from '../services/feedbackService';

export const useFeedbackStore = defineStore('feedback', () => {
  const sending = ref(false);
  const error = ref('');

  async function send(input: FeedbackInput): Promise<boolean> {
    sending.value = true;
    error.value = '';
    try {
      await FeedbackService.send(input);
      return true;
    } catch (e: any) {
      error.value = e?.message || 'Could not send feedback.';
      return false;
    } finally {
      sending.value = false;
    }
  }

  return { sending, error, send };
});
