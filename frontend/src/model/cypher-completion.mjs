/** @typedef {"vertices"|"edges"|"properties"|"group"|"invalid"} Kind */
/** @typedef {{kind:Kind,labels:string[]}} Binding */
/** @typedef {Binding & {open:string,variable:string|null,parent:Frame|undefined,quantified:boolean,local:string|null}} Frame */
/** @typedef {{name:string,title:string,description:string}} Item */
/** @typedef {{vertices:(Item & {properties:Item[]})[],edges:(Item & {properties:Item[]})[]}} Catalog */
/** @typedef {{label:string,type:string,detail:string,info?:string,search?:string,apply?:string}} Candidate */
// 仅列出当前Cypher.g4支持的只读语法；补全不是语法验证，不承诺候选在任意位置都可执行。
export const cypherKeywords = [
  "MATCH",
  "CALL",
  "WHERE",
  "RETURN",
  "DISTINCT",
  "ORDER BY",
  "ASC",
  "DESC",
  "SKIP",
  "LIMIT",
  "AS",
  "AND",
  "OR",
  "NOT",
  "IN",
  "IS NULL",
  "IS NOT NULL",
  "CASE",
  "WHEN",
  "THEN",
  "ELSE",
  "END",
  "TRUE",
  "FALSE",
  "NULL",
];
export const cypherFunctions = [
  "count",
  "sum",
  "avg",
  "min",
  "max",
  "length",
  "nodes",
  "relationships",
  "shortestPath",
  "toInteger",
  "all",
  "any",
  "none",
  "single",
];
const identifier = /^[A-Za-z_][A-Za-z_0-9]*$/;

/** 屏蔽字符串/注释内容，避免伪造变量声明或在中文业务值中插入技术名称。 */
/** @param {string} text */
function tokens(text) {
  const result = [];
  let i = 0;
  while (i < text.length) {
    const start = i,
      ch = text[i];
    if (/\s/.test(ch)) {
      i++;
      continue;
    }
    if (ch === "'" || ch === '"' || ch === "`") {
      const quote = ch;
      i++;
      let closed = false;
      while (i < text.length) {
        if (text[i] === "\\") {
          i += 2;
          continue;
        }
        if (text[i++] === quote) {
          closed = true;
          break;
        }
      }
      if (!closed) return { values: result, blocked: true };
      result.push({ text: "<literal>", start, end: i });
      continue;
    }
    if (text.startsWith("//", i)) {
      const end = text.indexOf("\n", i + 2);
      if (end < 0) return { values: result, blocked: true };
      i = end + 1;
      continue;
    }
    if (text.startsWith("/*", i)) {
      const end = text.indexOf("*/", i + 2);
      if (end < 0) return { values: result, blocked: true };
      i = end + 2;
      continue;
    }
    const word = /^[A-Za-z_][A-Za-z_0-9]*/.exec(text.slice(i));
    if (word) {
      i += word[0].length;
      result.push({ text: word[0], start, end: i });
      continue;
    }
    if (/\d/.test(ch)) {
      while (i < text.length && /[\d.]/.test(text[i])) i++;
      result.push({ text: "<number>", start, end: i });
      continue;
    }
    const arrow = text.slice(i, i + 2);
    if (["->", "<-"].includes(arrow)) i += 2;
    else i++;
    result.push({ text: text.slice(start, i), start, end: i });
  }
  return { values: result, blocked: false };
}

/** @param {{text:string,start:number,end:number}[]} values */
function patterns(values) {
  const stack = /** @type {Frame[]} */ ([]),
    variables = new Map(/** @type {[string,Binding][]} */ ([]));
  let clause = "";
  /** @param {Frame} frame */
  function bind(frame) {
    if (!frame.variable) return;
    const previous = variables.get(frame.variable);
    // 同名变量跨MATCH重新约束时保留已知类型；非法点/边混用不猜测属性。
    if (previous && previous.kind !== frame.kind) {
      variables.set(frame.variable, { kind: "invalid", labels: [] });
      return;
    }
    variables.set(frame.variable, {
      kind: frame.kind,
      labels: [...new Set([...(previous?.labels ?? []), ...frame.labels])],
    });
  }
  for (let i = 0; i < values.length; i++) {
    const word = values[i].text,
      previous = values[i - 1]?.text,
      frame = stack.at(-1);
    if (
      !stack.length &&
      ["MATCH", "WHERE", "RETURN", "ORDER", "LIMIT", "SKIP"].includes(
        word.toUpperCase(),
      )
    )
      clause = word.toUpperCase();
    if (["(", "[", "{"].includes(word)) {
      const kind =
        word === "(" &&
        clause === "MATCH" &&
        ["MATCH", "-", "->", "<-", ",", "="].includes(
          previous?.toUpperCase() ?? "",
        )
          ? "vertices"
          : word === "[" &&
              clause === "MATCH" &&
              ["-", "<-"].includes(previous ?? "")
            ? "edges"
            : word === "{" && ["vertices", "edges"].includes(frame?.kind ?? "")
              ? "properties"
              : "group";
      stack.push({
        open: word,
        kind,
        variable: null,
        labels: [],
        parent: frame,
        quantified:
          word === "(" &&
          ["ALL", "ANY", "NONE", "SINGLE"].includes(
            previous?.toUpperCase() ?? "",
          ),
        local: null,
      });
      continue;
    }
    if ([")", "]", "}"].includes(word)) {
      if (stack.length) {
        const closed = stack.pop();
        if (closed && ["vertices", "edges"].includes(closed.kind)) bind(closed);
      }
      continue;
    }
    if (
      frame &&
      ["vertices", "edges"].includes(frame.kind) &&
      identifier.test(word)
    ) {
      if (previous === frame.open) frame.variable = word;
      else if (previous === ":" || (frame.kind === "edges" && previous === "|"))
        frame.labels.push(word);
    }
    if (frame?.quantified && previous === "(" && identifier.test(word))
      frame.local = word;
  }
  return { stack, variables };
}

/** @param {import("./types").Schema|null|undefined} schema @param {import("./types").Draft["editor"]} [editor] @returns {Catalog} */
export function completionCatalog(
  schema,
  editor = { vertices: {}, edges: {} },
) {
  /** @type {Catalog} */
  const catalog = { vertices: [], edges: [] };
  for (const kind of /** @type {const} */ (["vertices", "edges"]))
    for (const [name, mapping] of Object.entries(schema?.[kind] ?? {})) {
      const appearance = editor?.[kind]?.[name];
      catalog[kind].push({
        name,
        title: appearance?.displayName ?? "",
        description: appearance?.description ?? "",
        properties: Object.keys(mapping.properties ?? {}).map((property) => ({
          name: property,
          title: appearance?.properties?.[property]?.displayName ?? "",
          description: appearance?.properties?.[property]?.description ?? "",
          owner: name,
        })),
      });
    }
  return catalog;
}

/** 有界轻量上下文补全；只读模型快照，中文说明参与搜索但插入的始终是英文技术名。 */
/** @param {string} text @param {number} position @param {Catalog|null|undefined} catalog @param {string[]} [parameterNames] @param {boolean} [explicit] */
export function cypherCompletions(
  text,
  position,
  catalog,
  parameterNames = [],
  explicit = false,
) {
  if (text.length > 200000 || position < 0 || position > text.length)
    return null;
  const before = text.slice(0, position);
  if (tokens(before).blocked) return null;
  const word = /[\p{L}\p{N}_]*$/u.exec(before)?.[0] ?? "";
  const from = position - word.length,
    parsed = tokens(text.slice(0, from));
  const values = parsed.values,
    last = values.at(-1)?.text;
  const { stack, variables } = patterns(values);
  const frame = stack.at(-1);
  /** @type {Candidate[]} */
  let candidates = [];
  let start = from;
  /** @param {Item} item @param {string} type @param {string} kind @returns {Candidate} */
  function option(item, type, kind) {
    return {
      label: item.name,
      type,
      detail: [kind, item.title].filter(Boolean).join(" · "),
      info: item.description || undefined,
      search: item.title,
    };
  }
  /** @param {Binding|undefined} binding @returns {Candidate[]} */
  function properties(binding) {
    if (!binding || (binding.kind !== "vertices" && binding.kind !== "edges"))
      return [];
    const items = catalog?.[binding.kind] ?? [],
      merged = new Map(/** @type {[string,Candidate][]} */ ([]));
    for (const item of items) {
      if (binding.labels.length && !binding.labels.includes(item.name))
        continue;
      for (const property of item.properties) {
        const current = merged.get(property.name);
        if (current) current.detail += ` / ${item.name}`;
        else merged.set(property.name, option(property, "property", item.name));
      }
    }
    return [...merged.values()];
  }
  const procedure = values[0]?.text.toUpperCase() === "CALL";
  if (procedure && values.length === 1) {
    candidates = [
      {
        label: "algo.reachability",
        type: "function",
        apply: "algo.reachability($options)",
        detail: "多起点影响范围 · 需要options对象参数",
      },
      {
        label: "algo.weightedShortestPath",
        type: "function",
        apply: "algo.weightedShortestPath($options)",
        detail: "3B非负权最短路径 · 需要options对象参数",
      },
      {
        label: "algo.jaccard",
        type: "function",
        apply: "algo.jaccard($options)",
        detail: "有界共同邻居及Jaccard相似度",
      },
      {
        label: "algo.cycleDetection",
        type: "function",
        apply: "algo.cycleDetection($options)",
        detail: "有向诱导子图判环及拓扑排序",
      },
    ];
  } else if (
    procedure &&
    values.length === 3 &&
    values[1]?.text.toLowerCase() === "algo" &&
    last === "."
  ) {
    candidates = [
      {
        label: "reachability",
        type: "function",
        apply: "reachability($options)",
        detail: "完整范围、最近距离及稳定来源",
      },
      {
        label: "weightedShortestPath",
        type: "function",
        apply: "weightedShortestPath($options)",
        detail: "非负权最短路径、精确总成本",
      },
      {
        label: "jaccard",
        type: "function",
        apply: "jaccard($options)",
        detail: "有界共同邻居及Jaccard相似度",
      },
      {
        label: "cycleDetection",
        type: "function",
        apply: "cycleDetection($options)",
        detail: "有向诱导子图判环及拓扑排序",
      },
    ];
  } else if (last === "$" && values.at(-1)?.end === from) {
    start = from - 1;
    candidates = [...new Set(parameterNames)]
      .filter((name) => identifier.test(name))
      .map((name) => ({
        label: "$" + name,
        type: "variable",
        detail: "查询参数",
        search: name,
      }));
  } else if (procedure) {
    // 固定过程不能组合RETURN/YIELD/LIMIT，完成调用后不提示普通MATCH关键字。
    candidates = [];
  } else if (
    last === "." &&
    values.at(-2) &&
    identifier.test(values.at(-2)?.text ?? "")
  ) {
    const variable = values.at(-2)?.text ?? "";
    // 列表谓词的局部变量可能来自异类路径，不能沿用同名外部变量的属性。
    candidates = stack.some((item) => item.local === variable)
      ? []
      : properties(variables.get(variable));
  } else if (
    frame &&
    (frame.kind === "vertices" || frame.kind === "edges") &&
    (last === ":" || (frame.kind === "edges" && last === "|"))
  ) {
    candidates = (catalog?.[frame.kind] ?? []).map((item) =>
      option(item, "type", frame.kind === "vertices" ? "点标签" : "边类型"),
    );
  } else if (frame?.kind === "properties" && ["{", ","].includes(last ?? "")) {
    const parent = frame.parent;
    if (!parent) return null;
    candidates = properties({
      kind: parent.kind,
      labels: parent.labels.length
        ? parent.labels
        : (variables.get(parent.variable ?? "")?.labels ?? []),
    });
  } else {
    // 属性值、参数列表及冒号后的非法上下文不混入关键字。
    if (last === ":" || last === "$" || (!word && !explicit)) return null;
    candidates = [
      ...cypherKeywords.map((label) => ({
        label,
        type: "keyword",
        detail: "只读关键字",
      })),
      ...cypherFunctions.map((label) => ({
        label,
        type: "function",
        apply: label + "(",
        detail: "函数",
      })),
      ...[...variables.keys()].map((label) => ({
        label,
        type: "variable",
        detail: "已绑定变量",
      })),
    ];
  }
  const prefix = word.toLowerCase();
  const options = candidates
    .filter(
      (candidate) =>
        !prefix ||
        candidate.label.toLowerCase().startsWith(prefix) ||
        candidate.search?.toLowerCase().includes(prefix),
    )
    .sort((a, b) => a.label.localeCompare(b.label))
    .slice(0, 100)
    .map(({ search, ...value }) => value);
  const to =
    position + (/^[\p{L}\p{N}_]*/u.exec(text.slice(position))?.[0].length ?? 0);
  return options.length ? { from: start, to, options, filter: false } : null;
}
