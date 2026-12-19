import { usePagedList } from "../model/usePagedList";
import { useEffect, useState } from "react";
import { parse } from "lossless-json";
import { api, ApiError, pretty, resource } from "../model/client";
import { randomId } from "../model/ids.mjs";
import { sameJson } from "../model/equality.mjs";
import { localAnalysisDefinitions } from "../model/local-analysis.mjs";
import { weightedShortestPathDefinitions } from "../model/weighted-shortest-path.mjs";
import { reachabilityDefinitions } from "../model/reachability.mjs";
import type {
  Published,
  QueryAsset,
  QueryContent,
  QuerySummary,
  QueryInspection,
  Result,
  Version,
} from "../model/types";
import type { QueryInput } from "../pages/QueryPage";
import type { TrackedCall } from "../model/useExecutions";

type Props = {
  graph: string;
  input: QueryInput;
  disabled: boolean;
  onChange: (input: QueryInput) => void;
  onRun: (
    work: (execute: TrackedCall) => Promise<Result>,
    input: QueryInput,
  ) => Promise<void>;
  onDirty: (dirty: boolean) => void;
  onBusy: (busy: boolean) => void;
  onAttention?: (message: string) => void;
};
/** 查询资产与执行历史独立；载入旧修订不修改最新修订，更新必须显式CAS保存。 */
export function QueryLibrary({
  graph,
  input,
  disabled,
  onChange,
  onRun,
  onDirty,
  onBusy,
  onAttention,
}: Props) {
  const [asset, setAsset] = useState<QueryAsset | null>(null),
    [head, setHead] = useState<Version>(0);
  const [history, setHistory] = useState<QuerySummary[]>([]),
    [before, setBefore] = useState<Version | null>(null);
  const [name, setName] = useState(""),
    [description, setDescription] = useState(""),
    [definitions, setDefinitions] = useState("{}");
  const [baseline, setBaseline] = useState(() =>
    pretty({
      name: "",
      description: "",
      cypher: input.cypher,
      definitions: "{}",
    }),
  );
  const [busy, setBusy] = useState(false),
    [error, setError] = useState(""),
    [notice, setNotice] = useState("");
  const [inspection, setInspection] = useState<QueryInspection | null>(null);
  const [saveAttempt, setSaveAttempt] = useState<string | null>(null);
  useEffect(() => {
    onAttention?.(
      saveAttempt
        ? "查询保存结果待确认，请打开查询库核对原标识"
        : error
          ? `查询资产：${error}`
          : "",
    );
  }, [saveAttempt, error, onAttention]);
  const dirty =
    pretty({ name, description, cypher: input.cypher, definitions }) !==
    baseline;
  useEffect(() => {
    onDirty(dirty || saveAttempt != null);
  }, [dirty, saveAttempt, onDirty]);
  useEffect(() => {
    onBusy(busy);
  }, [busy, onBusy]);
  useEffect(() => {
    setInspection(null);
  }, [input, asset]);
  const {
    items,
    nextAfter: after,
    loading: listBusy,
    list: listing,
  } = usePagedList<QuerySummary>(
    graph,
    (cursor) =>
      api(
        resource(
          graph,
          `queries?limit=20${cursor ? "&after=" + encodeURIComponent(cursor) : ""}`,
        ),
      ),
    (item) => item.id,
  );
  useEffect(() => {
    void listing().catch((e) => setError(e.message));
  }, [graph]);
  function content(): QueryContent {
    const parameters = parse(definitions);
    if (
      !parameters ||
      typeof parameters !== "object" ||
      Array.isArray(parameters)
    )
      throw new Error("参数定义必须为JSON对象");
    return {
      name,
      description,
      cypher: input.cypher,
      parameters: parameters as QueryContent["parameters"],
    };
  }
  function install(value: QueryAsset, latest: Version, supplied?: string) {
    setAsset(value);
    setHead(latest);
    setName(value.content.name);
    setDescription(value.content.description ?? "");
    const text = pretty(value.content.parameters);
    setDefinitions(text);
    setBaseline(
      pretty({
        name: value.content.name,
        description: value.content.description ?? "",
        cypher: value.content.cypher,
        definitions: text,
      }),
    );
    const defaults: Record<string, unknown> = {};
    for (const [key, definition] of Object.entries(value.content.parameters))
      if (definition.defaultJson != null)
        defaults[key] = parse(definition.defaultJson);
    onChange({
      cypher: value.content.cypher,
      parameters: supplied ?? pretty(defaults),
      queryRef: { id: value.id, revision: value.revision },
    });
  }
  useEffect(() => {
    const reference = input.queryRef;
    if (
      !reference ||
      (asset?.id === reference.id &&
        String(asset.revision) === String(reference.revision) &&
        input.cypher === asset.content.cypher)
    )
      return;
    let active = true;
    setBusy(true);
    setError("");
    void Promise.all([
      api<QueryAsset>(
        resource(
          graph,
          `queries/${reference.id}?revision=${reference.revision}`,
        ),
      ),
      api<QueryAsset>(resource(graph, `queries/${reference.id}`)),
      api<{ items: QuerySummary[]; nextBefore: Version | null }>(
        resource(graph, `queries/${reference.id}/history?limit=20`),
      ),
    ])
      .then(([selected, latest, page]) => {
        if (!active) return;
        install(selected, latest.revision, input.parameters);
        setHistory(page.items);
        setBefore(page.nextBefore);
        setNotice(
          `已载入卡片查询 · revision ${selected.revision} · 最新 revision ${latest.revision}`,
        );
      })
      .catch((e) => {
        if (active) setError(e.message);
      })
      .finally(() => {
        if (active) setBusy(false);
      });
    return () => {
      active = false;
      setBusy(false);
    };
  }, [graph, input.queryRef]);
  async function histories(id: string, cursor?: Version) {
    const page = await api<{
      items: QuerySummary[];
      nextBefore: Version | null;
    }>(
      resource(
        graph,
        `queries/${id}/history?limit=20${cursor ? "&beforeRevision=" + String(cursor) : ""}`,
      ),
    );
    setHistory((old) => (cursor ? [...old, ...page.items] : page.items));
    setBefore(page.nextBefore);
  }
  async function load(id: string, revision?: Version) {
    if (
      dirty &&
      !window.confirm("放弃未保存的查询语句、名称和参数定义，载入所选修订？")
    )
      return;
    setBusy(true);
    setError("");
    setNotice("");
    try {
      const latest = await api<QueryAsset>(resource(graph, `queries/${id}`));
      const selected =
        revision == null || String(revision) === String(latest.revision)
          ? latest
          : await api<QueryAsset>(
              resource(graph, `queries/${id}?revision=${revision}`),
            );
      install(selected, latest.revision);
      if (saveAttempt === id) setSaveAttempt(null);
      await histories(id);
      setNotice(
        `已载入 revision ${selected.revision} · 最新 revision ${latest.revision}`,
      );
    } catch (e) {
      setError((e as Error).message);
    } finally {
      setBusy(false);
    }
  }
  async function save(copy: boolean) {
    if (saveAttempt) {
      setError("请先读取本次保存结果，或明确结束保存恢复");
      return;
    }
    setBusy(true);
    setError("");
    setNotice("");
    let committed = false;
    try {
      const mapping = await api<Published>(`/graphs/${graph}/schema`),
        id = copy || !asset ? randomId() : asset.id;
      const snapshot = content();
      // 发请求前保留新UUID；响应丢失时不能再生成一个UUID静默重复创建。
      setSaveAttempt(id);
      const value = await api<QueryAsset>(resource(graph, `queries/${id}`), {
        expectedRevision: copy || !asset ? 0 : head,
        mappingVersion: mapping.version,
        content: snapshot,
      });
      // 保存后保留用户本次运行参数，不用默认值覆盖它们。
      const parameters = input.parameters;
      install(value, value.revision);
      onChange({
        cypher: value.content.cypher,
        parameters,
        queryRef: { id: value.id, revision: value.revision },
      });
      committed = true;
      setSaveAttempt(null);
      setNotice(`查询已保存 · revision ${value.revision}`);
      await listing();
      await histories(id);
    } catch (e) {
      if (e instanceof ApiError && e.status >= 400 && e.status < 500)
        setSaveAttempt(null);
      setError(
        (e as Error).message +
          (committed
            ? "；查询已保存，列表或历史回读失败，请重新读取"
            : "；当前编辑已保留，结果未知时先重读最新修订"),
      );
    } finally {
      setBusy(false);
    }
  }
  async function inspect(execute = false, accepted = false) {
    if (!asset) return;
    setBusy(true);
    setError("");
    try {
      const mapping = await api<Published>(`/graphs/${graph}/schema`);
      const body = {
        revision: asset.revision,
        mappingVersion: mapping.version,
        parameters: input.parameters,
      };
      const state = await api<QueryInspection>(
        resource(graph, `queries/${asset.id}/inspect`),
        body,
        "POST",
      );
      setInspection(state);
      if (!execute || state.status === "NEEDS_REPAIR") return;
      if (
        state.status === "REVIEW_REQUIRED" &&
        (!accepted ||
          !inspection ||
          !sameJson(inspection.current, state.current))
      )
        return;
      // 展示并传递实际生效的参数，转成独立卡片时也保留查询资产的默认值。
      const effective: Record<string, unknown> = {};
      for (const [key, definition] of Object.entries(asset.content.parameters))
        if (definition.defaultJson != null)
          effective[key] = parse(definition.defaultJson);
      Object.assign(effective, parse(input.parameters));
      const snapshot = {
        ...input,
        parameters: pretty(effective),
        queryRef: { id: asset.id, revision: asset.revision },
      };
      onChange(snapshot);
      await onRun(
        (execute) =>
          execute(resource(graph, `queries/${asset.id}/execute`), {
            ...body,
            acceptedBinding: accepted ? state.bindingDigest : null,
          }),
        snapshot,
      );
    } catch (e) {
      setError((e as Error).message);
    } finally {
      setBusy(false);
    }
  }
  const locked = busy || disabled;
  const executable = asset != null && !dirty;
  return (
    <section className="panel query-library" aria-label="保存查询资产">
      <h2>保存查询</h2>
      <p className="subtle">
        保存语句、参数定义和不可变修订。执行历史只保留在当前会话中
      </p>
      <div className="query-asset-list">
        {items.map((item) => (
          <button
            disabled={locked}
            key={item.id}
            onClick={() => void load(item.id)}
          >
            {item.name} · revision {String(item.revision)}
          </button>
        ))}
        <button
          disabled={locked || listBusy}
          onClick={() => void listing().catch((e) => setError(e.message))}
        >
          刷新查询列表
        </button>
        {after && (
          <button
            disabled={locked || listBusy}
            onClick={() =>
              void listing(after).catch((e) => setError(e.message))
            }
          >
            更多查询
          </button>
        )}
      </div>
      <fieldset disabled={locked}>
        <label>
          查询名称
          <input
            aria-label="保存查询名称"
            value={name}
            onChange={(e) => setName(e.target.value)}
            maxLength={128}
          />
        </label>
        <label>
          查询说明
          <textarea
            aria-label="保存查询说明"
            value={description}
            onChange={(e) => setDescription(e.target.value)}
            maxLength={4000}
          />
        </label>
        <label>
          参数定义 JSON
          <textarea
            aria-label="查询参数定义"
            className="code parameters"
            value={definitions}
            onChange={(e) => setDefinitions(e.target.value)}
          />
        </label>
        <p className="subtle">
          类型：STRING、INTEGER、DECIMAL、STRING_LIST、NUMBER_LIST、REACHABILITY_OPTIONS、WEIGHTED_PATH_OPTIONS、JACCARD_OPTIONS、CYCLE_OPTIONS。每项声明
          type、required；defaultJson
          为JSON值原文，算法参数必须设置完整默认值。默认值不覆盖本次输入
        </p>
        <div className="actions">
          <button
            hidden={!/^\s*CALL\b/i.test(input.cypher)}
            onClick={() => {
              try {
                const value = parse(input.parameters);
                if (!value || typeof value !== "object" || Array.isArray(value))
                  throw new Error("查询参数必须为JSON对象");
                setDefinitions(
                  pretty(
                    (/\balgo\.(jaccard|cycleDetection)\s*\(/i.test(input.cypher)
                      ? localAnalysisDefinitions
                      : /\balgo\.weightedShortestPath\s*\(/i.test(input.cypher)
                        ? weightedShortestPathDefinitions
                        : reachabilityDefinitions)(
                      input.cypher,
                      value as Record<string, unknown>,
                    ),
                  ),
                );
                setError("");
              } catch (failure) {
                setError((failure as Error).message);
              }
            }}
          >
            从当前参数生成算法定义
          </button>
          <button
            disabled={!name.trim() || saveAttempt != null}
            onClick={() => void save(false)}
          >
            {asset ? "保存新修订" : "保存为查询"}
          </button>
          <button
            disabled={!name.trim() || saveAttempt != null}
            onClick={() => void save(true)}
          >
            另存查询
          </button>
          <button disabled={!executable} onClick={() => void inspect()}>
            检查当前映射
          </button>
          <button disabled={!executable} onClick={() => void inspect(true)}>
            执行保存修订
          </button>
        </div>
      </fieldset>
      {asset && (
        <p className="subtle">
          查询 {asset.id} · 当前载入 revision {String(asset.revision)} · 最新
          revision {String(head)} · 验证映射 version{" "}
          {String(asset.validation.mappingVersion)}
          {dirty ? " · 编辑尚未保存" : ""}
        </p>
      )}
      {saveAttempt && (
        <div className="notice" aria-label="查询保存恢复">
          <p>本次保存标识 {saveAttempt} · 保存结果待确认，请先读取原标识</p>
          <button disabled={locked} onClick={() => void load(saveAttempt)}>
            读取本次保存结果
          </button>
          <button
            disabled={locked}
            onClick={() => {
              if (window.confirm("原保存可能已经成功，确定结束本次恢复？"))
                setSaveAttempt(null);
            }}
          >
            结束本次保存恢复
          </button>
        </div>
      )}
      {asset && (
        <details>
          <summary>查询修订历史</summary>
          {history.map((item) => (
            <button
              disabled={locked}
              key={String(item.revision)}
              onClick={() => void load(asset.id, item.revision)}
            >
              载入 revision {String(item.revision)} · {item.savedAt}
            </button>
          ))}
          {before && (
            <button
              disabled={locked}
              onClick={() =>
                void histories(asset.id, before).catch((e) =>
                  setError(e.message),
                )
              }
            >
              更多修订
            </button>
          )}
        </details>
      )}
      {inspection && (
        <div aria-label="查询映射检查">
          <p className={inspection.status === "READY" ? "notice" : "error"}>
            {inspection.status} · version {String(inspection.mappingVersion)} ·{" "}
            {inspection.message}
          </p>
          <details>
            <summary>旧绑定与当前绑定</summary>
            <pre>
              {pretty({
                previous: inspection.previous,
                current: inspection.current,
              })}
            </pre>
          </details>
          {inspection.status === "REVIEW_REQUIRED" && (
            <button
              disabled={locked || !executable}
              onClick={() => void inspect(true, true)}
            >
              已核对口径，按当前映射试跑
            </button>
          )}
        </div>
      )}
      {notice && (
        <p role="status" className="notice">
          {notice}
        </p>
      )}
      {error && (
        <p role="alert" className="error">
          {error}
        </p>
      )}
    </section>
  );
}
