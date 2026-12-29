import { array, distinct, object, oneOf, requireData, text, timestamp } from './contract';
import { personalRequest, uuid, type Pilot } from './personal';

export function parseSuggestions(raw: unknown, limit: number) {
  const result = object(raw);
  requireData(
    limit >= 1 &&
      limit <= 10 &&
      /^[A-Za-z0-9_-]{1,64}\/[1-9]\d{0,18}$/.test(text(result.dictionaryVersion)),
  );
  return distinct(
    array(result.suggestions, limit).map((row) => {
      const value = object(row);
      return {
        text: text(value.text, 128),
        kind: oneOf(value.kind, [
          'title',
          'translation',
          'alias',
          'pinyin',
          'initials',
          'correction',
        ]),
      };
    }),
    (v) => v.text,
  );
}

export type Suggestion = ReturnType<typeof parseSuggestions>[number];
export async function suggest(p: Pilot, prefix: string, signal: AbortSignal) {
  const limit = 6;
  const raw = await personalRequest(
    p,
    '/api/me/suggestions',
    signal,
    { prefix: text(prefix, 64), locale: 'zh', limit },
    undefined,
    'post',
  );
  return parseSuggestions(raw, limit);
}

export function parseSamples(raw: unknown) {
  const values = array(raw, 4);
  requireData(values.length >= 2);
  return distinct(
    values.map((v) => {
      const record = object(v);
      const type = oneOf(record.mediaType, ['image/png', 'image/jpeg']);
      const encoded = text(record.data, 256 * 1024);
      requireData(/^[A-Za-z0-9+/]+=*$/.test(encoded));
      const binary = atob(encoded);
      requireData(
        binary.length > 16 &&
          binary.startsWith(type === 'image/png' ? '\x89PNG\r\n\x1a\n' : '\xff\xd8\xff'),
      );
      const bytes = Uint8Array.from(binary, (c) => c.charCodeAt(0));
      return { label: text(record.label, 32), blob: new Blob([bytes], { type }) };
    }),
    (v) => v.label,
  );
}

export type Sample = ReturnType<typeof parseSamples>[number];
export async function samplePosters(p: Pilot, signal: AbortSignal) {
  return parseSamples(await personalRequest(p, '/api/me/image-examples', signal));
}

export function parseImage(raw: unknown) {
  const v = object(raw);
  const state = oneOf(v.state, ['PENDING', 'READY', 'EXPIRED', 'DELETED']);
  requireData((v.imageRef != null) === (state === 'READY'));
  return {
    state,
    imageRef: v.imageRef == null ? null : uuid(v.imageRef),
    expiresAt: timestamp(v.expiresAt),
  };
}
export type ImageStatus = ReturnType<typeof parseImage>;

export async function imageStatus(
  p: Pilot,
  id: string,
  signal: AbortSignal,
  action: 'read' | 'remove' | Sample,
) {
  const raw = await personalRequest(
    p,
    '/api/me/images/' + uuid(id),
    signal,
    typeof action === 'object' ? action.blob : undefined,
    undefined,
    action === 'remove' ? 'delete' : undefined,
  );
  const status = parseImage(raw);
  if (action === 'remove') requireData(status.state === 'DELETED');
  return status;
}
