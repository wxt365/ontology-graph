import { isLosslessNumber } from "lossless-json";
import { sameJson } from "./equality.mjs";
import { assertDraft } from "./draft.mjs";
import { logicalDraft, assertLogical } from "./logical.mjs";

const absent = Symbol("absent");
/** @param {unknown} v @returns {v is Record<string, unknown>} */
const object = (v) =>
  v != null &&
  typeof v === "object" &&
  !Array.isArray(v) &&
  !isLosslessNumber(v);
/** @param {unknown} a @param {unknown} b */
const equal = (a, b) =>
  a === absent || b === absent ? a === b : sameJson(a, b);
/** @param {unknown} v */
const slot = (v) => ({ present: v !== absent, value: v === absent ? null : v });
/** @param {string[]} path */
const pointer = (path) =>
  "/" +
  path.map((p) => p.replaceAll("~", "~0").replaceAll("/", "~1")).join("/");

/**
 * 三方比较只生成候选，不写服务端。数组整体选择，删除/修改不自动复活，
 * 数值保留精度；逻辑模型合并后重新投影，不单独合并派生schema/editor。
 * @param {import("./types").Draft} base
 * @param {import("./types").Draft} local
 * @param {import("./types").Draft} remote
 * @param {Record<string, "local" | "remote">} choices
 */
export function mergeDraft(base, local, remote, choices = {}) {
  [base, local, remote].forEach(assertDraft);
  /** @type {{path:string,kind:"same"|"remote"|"local"|"conflict",base:ReturnType<typeof slot>,local:ReturnType<typeof slot>,remote:ReturnType<typeof slot>}[]} */
  const entries = [];
  let unresolved = 0;
  /** @param {unknown} b @param {unknown} l @param {unknown} r @param {string[]} path @param {boolean} [atomic] @returns {unknown} */
  function visit(b, l, r, path, atomic = false) {
    if (equal(b, l) && equal(b, r)) return b;
    if (!atomic && object(b) && object(l) && object(r)) {
      const out = {};
      const keys = new Set([
        ...Object.keys(b),
        ...Object.keys(l),
        ...Object.keys(r),
      ]);
      // 同一标签的库与表必须整体选择，防止把两边的修改拼成第三个来源。
      if (
        path.length === 3 &&
        ["schema", "logical"].includes(path[0]) &&
        ["vertices", "edges"].includes(path[1]) &&
        (keys.has("catalog") || keys.has("database"))
      ) {
        const fields = ["catalog", "database", "table"];
        /** @param {Record<string,unknown>} item */
        const location = (item) =>
          Object.fromEntries(
            fields
              .filter((key) => Object.hasOwn(item, key))
              .map((key) => [key, item[key]]),
          );
        const selected = visit(
          location(b),
          location(l),
          location(r),
          [...path, "source"],
          true,
        );
        Object.assign(out, selected);
        fields.forEach((field) => keys.delete(field));
      }
      for (const key of [...keys].sort()) {
        /** @param {Record<string,unknown>} v */
        const get = (v) => (Object.hasOwn(v, key) ? v[key] : absent);
        const value = visit(get(b), get(l), get(r), [...path, key]);
        // 技术名可以是__proto__，不能使用原型赋值器。
        if (value !== absent)
          Object.defineProperty(out, key, {
            value,
            enumerable: true,
            writable: true,
            configurable: true,
          });
      }
      return out;
    }
    if (entries.length >= 1000)
      throw new Error("差异超过1000项，请另存本地副本后分批处理");
    const key = pointer(path);
    const kind = equal(l, r)
      ? "same"
      : equal(b, l)
        ? "remote"
        : equal(b, r)
          ? "local"
          : "conflict";
    const choice = Object.hasOwn(choices, key) ? choices[key] : undefined;
    entries.push({
      path: key,
      kind,
      base: slot(b),
      local: slot(l),
      remote: slot(r),
    });
    if (kind === "conflict" && choice !== "local" && choice !== "remote")
      unresolved++;
    return kind === "remote" || (kind === "conflict" && choice === "remote")
      ? r
      : l;
  }
  const flags = [base, local, remote].map((v) => Boolean(v.logical));
  const logical = flags.every(Boolean);
  const transition = flags.some(Boolean) && !logical;
  /** @param {import("./types").Draft} v */
  const content = (v) => {
    const { baseVersion, ...model } = v;
    return transition
      ? { baseVersion, model }
      : logical
        ? { baseVersion, logical: v.logical }
        : { baseVersion, ...model };
  };
  // 转换格式、恢复旧格式时把整个模型作为一项选择，避免拼接两套身份体系。
  let merged;
  if (transition) {
    const values = [base, local, remote].map(content);
    const baseVersion = visit(
      values[0].baseVersion,
      values[1].baseVersion,
      values[2].baseVersion,
      ["baseVersion"],
    );
    const models = values.map((v) => v.model);
    const model = visit(models[0], models[1], models[2], ["model"], true);
    if (!object(model)) throw new Error("合并模型必须为对象");
    merged = { baseVersion, ...model };
  } else {
    merged = visit(content(base), content(local), content(remote), []);
  }
  // 有冲突时先让用户逐项选择；完整候选还必须满足编辑器结构合同。
  let error = "";
  /** @type {import("./types").Draft|null} */
  let validated = null;
  if (!unresolved) {
    try {
      if (logical) {
        if (!object(merged)) throw new Error("合并结果必须为对象");
        merged = logicalDraft(
          /** @type {import("./types").Version} */ (merged.baseVersion),
          assertLogical(merged.logical),
        );
      }
      validated = assertDraft(merged);
    } catch (e) {
      error = `合并后的字段引用不一致：${e instanceof Error ? e.message : String(e)}。请调整选择或采用完整一方，再修复草稿`;
    }
  }
  return {
    entries,
    unresolved,
    error,
    merged: unresolved || error ? null : validated,
  };
}

/** 副本回读比较允许服务端补齐可选null字段；不用于三方差异，不改变实际保存格式/摘要。 */
/** @param {unknown} left @param {unknown} right */
export function sameStoredDraft(left, right) {
  /** @param {unknown} value */
  const normalized = (value) => {
    const draft = assertDraft(value);
    /** @param {unknown} value @returns {unknown} */
    function walk(value) {
      if (Array.isArray(value)) return value.map(walk);
      if (!object(value)) return value;
      return Object.fromEntries(
        Object.entries(value)
          .filter(([, v]) => v != null)
          .map(([k, v]) => [k, walk(v)]),
      );
    }
    return walk({
      ...draft,
      schema: {
        ...draft.schema,
        identityLabels: draft.schema.identityLabels ?? {},
      },
    });
  };
  return sameJson(normalized(left), normalized(right));
}
