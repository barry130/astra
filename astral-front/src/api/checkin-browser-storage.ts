import type { BrowserStorageInput } from './checkin';

const object = (value: unknown): value is Record<string, unknown> =>
  typeof value === 'object' && value !== null && !Array.isArray(value);

/** Parse only user supplied storage; errors never include names, origins or secret values. */
export function parseBrowserStorage(
  text: string,
  allowedOrigins: readonly string[],
): BrowserStorageInput {
  if (new TextEncoder().encode(text).byteLength > 256 * 1024)
    throw new Error('浏览器存储 JSON 不能超过 256 KiB');
  let data: unknown;
  try {
    data = JSON.parse(text);
  } catch {
    throw new Error('浏览器存储必须是合法 JSON');
  }
  if (
    !object(data) ||
    Object.keys(data).some((key) => key !== 'origins') ||
    !Array.isArray(data.origins) ||
    data.origins.length > 32
  )
    throw new Error('浏览器存储必须包含 origins 数组，最多 32 个来源');
  const seen = new Set<string>();
  const origins = data.origins.map((entry: unknown) => {
    if (
      !object(entry) ||
      Object.keys(entry).some((key) => !['origin', 'localStorage'].includes(key)) ||
      typeof entry.origin !== 'string' ||
      entry.origin.length > 1024 ||
      !allowedOrigins.includes(entry.origin) ||
      seen.has(entry.origin) ||
      !Array.isArray(entry.localStorage) ||
      entry.localStorage.length > 200
    )
      throw new Error('来源必须在站点允许范围内且不能重复，每个来源最多 200 个存储键');
    seen.add(entry.origin);
    const keys = new Set<string>();
    const localStorage = entry.localStorage.map((item: unknown) => {
      if (
        !object(item) ||
        Object.keys(item).length !== 2 ||
        typeof item.name !== 'string' ||
        typeof item.value !== 'string' ||
        item.name.length > 1024 ||
        item.value.length > 65536 ||
        keys.has(item.name)
      )
        throw new Error(
          '存储项必须是唯一的 name/value 字符串，键最多 1024 字符，值最多 65536 字符',
        );
      keys.add(item.name);
      return { name: item.name, value: item.value };
    });
    return { origin: entry.origin, localStorage };
  });
  return { origins };
}
