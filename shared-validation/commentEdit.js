// What an author signs when editing or deleting a comment — used by the browser and the relays.
// The content signature covers plaintext only, so it can neither authorise an edit of an encrypted
// comment (relays cannot read it) nor stop an older signed version from being put back.
import { canonicalJSON } from './canonical.js';

export function commentEditPayload(c) {
  return canonicalJSON({
    purpose: 'interpoll/comment-edit/v1',
    id: c.id,
    editedAt: Number(c.editedAt) || 0,
    content: c.content || '',
    deleted: !!c.deleted,
    isEncrypted: !!c.isEncrypted,
    encryptedContent: c.encryptedContent || '',
    authTag: c.authTag || '',
    contentSignature: c.contentSignature || '',
  });
}
