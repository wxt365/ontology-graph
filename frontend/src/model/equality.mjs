import { isLosslessNumber, compareNumber } from "lossless-json";
/** 比较服务端规范化后的 JSON，忽略对象键顺序；数值使用十进制精确比较。 */
/** @param {unknown} a @param {unknown} b @returns {boolean} */
export function sameJson(a, b) {
  /** @param {unknown} value */
  const numeric = (value) =>
    typeof value === "number" || isLosslessNumber(value);
  if (numeric(a) && numeric(b))
    return compareNumber(String(a), String(b)) === 0;
  if (a === b) return true;
  if (a == null || b == null || typeof a !== "object" || typeof b !== "object")
    return false;
  if (Array.isArray(a) || Array.isArray(b))
    return (
      Array.isArray(a) &&
      Array.isArray(b) &&
      a.length === b.length &&
      a.every((value, i) => sameJson(value, b[i]))
    );
  const keys = Object.keys(a);
  return (
    keys.length === Object.keys(b).length &&
    keys.every(
      (key) =>
        Object.hasOwn(b, key) &&
        sameJson(Reflect.get(a, key), Reflect.get(b, key)),
    )
  );
}
