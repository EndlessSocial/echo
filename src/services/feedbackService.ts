import config from '../config';

export type FeedbackKind = 'bug' | 'idea' | 'other';

export interface FeedbackInput {
  kind: FeedbackKind;
  message: string;
  contact?: string;
  path?: string;
}

/**
 * Sends in-app feedback to the relay (POST /api/user-feedback), which appends it to
 * data/feedback.jsonl on the server. Nothing is signed or published to Gun:
 * feedback goes to the team only.
 */
export class FeedbackService {
  static async send(input: FeedbackInput): Promise<void> {
    const res = await fetch(`${config.relay.api}/api/user-feedback`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        kind: input.kind,
        message: input.message.trim(),
        contact: input.contact?.trim() || '',
        path: input.path || '',
        appVersion: String(import.meta.env.VITE_BUILD_HASH || ''),
      }),
    });
    if (res.status === 429) throw new Error('Too many messages. Try again in a minute.');
    if (!res.ok) throw new Error('Could not send feedback. Check your connection and try again.');
  }
}
