import { useEffect, useMemo, useRef, useState } from "react";
import { api, ApiError, pretty, resource } from "../model/client";
import { mergeDraft, sameStoredDraft } from "../model/draft-merge.mjs";
import type { Draft, Document, Published, Version } from "../model/types";

/** 冲突处理只改本地候选；另存始终以expectedRevision=0创建目标草稿，不覆盖已有草稿。 */
export function DraftReconciliation({
  expanded,
  graph,
  base,
  local,
  revision,
  disabled,
  onLock,
  onApply,
  onSaved,
}: {
  expanded?: boolean;
  graph: string;
  base: Draft;
  local: Draft;
  revision: Version;
  disabled: boolean;
  onLock: (value: boolean) => void;
  onApply: (value: Draft, remote: Document<Draft>) => void;
  onSaved: () => void;
}) {
  const [remote, setRemote] = useState<Document<Draft> | null>(null),
    [choices, setChoices] = useState<Record<string, "local" | "remote">>({}),
    [working, setWorking] = useState(false),
    [target, setTarget] = useState(""),
    [message, setMessage] = useState(""),
    [failure, setFailure] = useState("");
  const [pending, setPending] = useState<{
    graph: string;
    content: Draft;
  } | null>(null);
  const generation = useRef(0);
  useEffect(() => {
    onLock(working || remote !== null || pending !== null);
  }, [working, remote, pending, onLock]);
  useEffect(
    () => () => {
      generation.current++;
      onLock(false);
    },
    [onLock],
  );
  const result = useMemo(() => {
    if (!remote) return null;
    try {
      return {
        value: mergeDraft(base, local, remote.content, choices),
        error: "",
      };
    } catch (e) {
      return { value: null, error: (e as Error).message };
    }
  }, [base, local, remote, choices]);
  async function compare() {
    const token = ++generation.current;
    setWorking(true);
    setFailure("");
    setMessage("");
    try {
      const doc = await api<Document<Draft>>(resource(graph, "draft"));
      if (token !== generation.current) return;
      setRemote(doc);
      setChoices({});
    } catch (e) {
      if (token === generation.current)
        setFailure(
          `未读取到可对照的草稿：${(e as Error).message}。本地编辑保留`,
        );
    } finally {
      if (token === generation.current) setWorking(false);
    }
  }
  function apply(value: Draft) {
    if (!remote) return;
    onApply(value, remote);
    setRemote(null);
    setChoices({});
    setMessage(
      "已应用到本地编辑器，尚未保存或发布；再次保存仍检查服务端revision",
    );
  }
  async function copy() {
    if (!/^[a-z][a-z0-9-]{0,63}$/.test(target) || target === graph) {
      setFailure("副本图标识须小写字母开头，最长64字符，且不同于当前图");
      return;
    }
    const token = ++generation.current;
    setWorking(true);
    setFailure("");
    setMessage("");
    let sent = false;
    try {
      // 目标基准来自实际观察值；404以外的错误不能当作未发布。
      let version: Version = 0;
      try {
        version = (await api<Published>(`/graphs/${target}/schema`)).version;
      } catch (e) {
        if (!(e instanceof ApiError) || e.status !== 404) throw e;
      }
      if (token !== generation.current) return;
      const content = { ...local, baseVersion: version };
      setPending({ graph: target, content });
      sent = true;
      const doc = await api<Document<Draft>>(resource(target, "draft"), {
        expectedRevision: 0,
        content,
      });
      if (token !== generation.current) return;
      if (!sameStoredDraft(doc.content, content))
        throw new Error("副本响应内容与发送快照不一致");
      setPending(null);
      setMessage(
        `已另存草稿副本 · ${target} · revision ${doc.revision}；原图编辑保留，目标尚未发布`,
      );
      onSaved();
    } catch (e) {
      if (token !== generation.current) return;
      const rejected =
        e instanceof ApiError && e.status >= 400 && e.status < 500;
      if (!sent || rejected) setPending(null);
      setFailure(
        `${(e as Error).message}。${sent && !rejected ? "副本结果未知，请先核对保存状态" : "未覆盖目标草稿"}，原图编辑保留`,
      );
    } finally {
      if (token === generation.current) setWorking(false);
    }
  }
  async function inspectCopy() {
    if (!pending) return;
    const token = ++generation.current;
    setWorking(true);
    setFailure("");
    setMessage("");
    try {
      const doc = await api<Document<Draft>>(resource(pending.graph, "draft"));
      if (token !== generation.current) return;
      if (!sameStoredDraft(doc.content, pending.content))
        throw new Error(
          "目标内容与本次副本快照不同，请单独打开目标核对，不能覆盖",
        );
      setMessage(
        `目标 ${pending.graph} 草稿可读取且与本次副本快照一致 · revision ${doc.revision}；未再次写入，目标尚未发布`,
      );
      setPending(null);
      onSaved();
    } catch (e) {
      if (token === generation.current)
        setFailure(
          `副本状态未确认：${(e as Error).message}。保留原快照与目标标识，不自动重试`,
        );
    } finally {
      if (token === generation.current) setWorking(false);
    }
  }
  const blocked = disabled || working;
  return (
    <section
      className="panel draft-reconciliation"
      aria-label="草稿冲突处理与副本"
    >
      <details open={expanded}>
        <summary hidden={expanded !== undefined}>并发编辑与草稿副本</summary>
        <p className="subtle">
          读取服务端草稿后，比较共同基线、本地和服务端。独立字段可合并，同字段冲突必须选择；应用只改编辑器，保存和发布仍需分别确认。
        </p>
        <button
          disabled={blocked || remote !== null || pending !== null}
          onClick={() => void compare()}
        >
          读取服务端草稿并对照
        </button>
        {remote && (
          <div aria-label="草稿三方差异">
            <p>
              本地基线 revision {String(revision)} · 对照服务端 revision{" "}
              {String(remote.revision)}
            </p>
            <p>
              {result?.value?.entries.length ?? 0} 项差异 ·{" "}
              {result?.value?.unresolved ?? 0} 项冲突待选择
            </p>
            {(result?.error || result?.value?.error) && (
              <p className="error" role="alert">
                {result.error || result.value?.error}
              </p>
            )}
            {result?.value?.entries.map((entry) => (
              <details key={entry.path}>
                <summary>
                  {entry.path} ·{" "}
                  {entry.kind === "conflict"
                    ? "冲突"
                    : entry.kind === "local"
                      ? "仅本地修改"
                      : entry.kind === "remote"
                        ? "仅服务端修改"
                        : "双方相同修改"}
                </summary>
                <div className="draft-diff-values">
                  {(["base", "local", "remote"] as const).map((side, i) => (
                    <div key={side}>
                      <strong>{["共同基线", "本地", "服务端"][i]}</strong>
                      <pre>
                        {entry[side].present
                          ? pretty(entry[side].value)
                          : "（不存在）"}
                      </pre>
                    </div>
                  ))}
                </div>
                {entry.kind === "conflict" && (
                  <select
                    aria-label={`冲突选择 ${entry.path}`}
                    value={choices[entry.path] ?? ""}
                    disabled={blocked}
                    onChange={(e) =>
                      setChoices((c) => ({
                        ...c,
                        [entry.path]: e.target.value as "local" | "remote",
                      }))
                    }
                  >
                    <option value="">请选择冲突处理</option>
                    <option value="local">采用本地</option>
                    <option value="remote">采用服务端</option>
                  </select>
                )}
              </details>
            ))}
            <div className="actions">
              <button
                disabled={blocked || !result?.value?.merged}
                onClick={() => apply(result!.value!.merged as Draft)}
              >
                应用合并候选
              </button>
              <button
                disabled={blocked}
                onClick={() => {
                  if (
                    window.confirm(
                      "保留完整本地作为候选？之后保存会替换本次对照的服务端改动，仍检查revision。",
                    )
                  )
                    apply(local);
                }}
              >
                保留完整本地并采用新revision
              </button>
              <button
                disabled={blocked}
                onClick={() => {
                  if (window.confirm("采用服务端完整草稿替换本地编辑？"))
                    apply(remote.content);
                }}
              >
                采用完整服务端草稿
              </button>
              <button
                disabled={blocked}
                onClick={() => {
                  setRemote(null);
                  setChoices({});
                }}
              >
                关闭对照并保留原编辑
              </button>
            </div>
          </div>
        )}
        <hr />
        <p className="subtle">
          另存当前本地草稿到没有草稿的图。保留逻辑UUID和映射，基准采用目标已观察到的发布版本；不复制查询、看板、检查和发布历史。
        </p>
        <label>
          副本图标识
          <input
            aria-label="副本图标识"
            disabled={blocked || pending !== null}
            value={target}
            onChange={(e) => setTarget(e.target.value)}
            maxLength={64}
          />
        </label>
        <button
          disabled={blocked || pending !== null}
          onClick={() => void copy()}
        >
          另存本地草稿副本
        </button>
        {pending && (
          <div className="notice">
            <p>副本结果待确认 · {pending.graph}</p>
            <button disabled={blocked} onClick={() => void inspectCopy()}>
              核对副本保存状态
            </button>
            <button
              disabled={blocked}
              onClick={() => {
                if (
                  window.confirm(
                    `结束副本状态核对？目标 ${pending.graph} 的请求可能已提交，请保留目标标识并单独核对，不能据此认定未写入。`,
                  )
                ) {
                  setMessage(
                    `副本 ${pending.graph} 的保存结果仍未知，请单独核对；没有再次写入`,
                  );
                  setPending(null);
                }
              }}
            >
              结束副本状态核对
            </button>
          </div>
        )}
        {failure && (
          <p className="error" role="alert">
            {failure}
          </p>
        )}
        {message && (
          <p className="notice" role="status">
            {message}
          </p>
        )}
      </details>
    </section>
  );
}
