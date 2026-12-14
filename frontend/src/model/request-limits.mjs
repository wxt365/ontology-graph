/** 只约束浏览器等待，不更改服务端执行期限，也不会取消或重试服务端查询。 */
export const DEFAULT_REQUEST_TIMEOUT_MS = 75_000;
export const DEFAULT_CONTROL_TIMEOUT_MS = 10_000;
export const MAX_REQUEST_TIMEOUT_MS = 3_600_000;

/** @param {unknown} value @param {string} name */
export function validateTimeout(value, name) {
  if (
    typeof value !== "number" ||
    !Number.isSafeInteger(value) ||
    value < 1 ||
    value > MAX_REQUEST_TIMEOUT_MS
  ) {
    throw new Error(`${name}必须为1到${MAX_REQUEST_TIMEOUT_MS}毫秒的整数`);
  }
  return value;
}

/** @param {Record<string, unknown>} env */
export function requestLimits(env) {
  /** @param {string} key @param {number} fallback */
  function read(key, fallback) {
    if (env[key] === undefined) return fallback;
    const raw = env[key];
    if (typeof raw !== "string" || !/^[0-9]+$/.test(raw)) {
      throw new Error(`${key}必须为整数毫秒`);
    }
    return validateTimeout(Number(raw), key);
  }
  return Object.freeze({
    requestTimeoutMs: read(
      "VITE_REQUEST_TIMEOUT_MS",
      DEFAULT_REQUEST_TIMEOUT_MS,
    ),
    controlTimeoutMs: read(
      "VITE_CONTROL_TIMEOUT_MS",
      DEFAULT_CONTROL_TIMEOUT_MS,
    ),
  });
}
