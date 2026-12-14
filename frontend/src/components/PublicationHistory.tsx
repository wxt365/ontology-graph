import { useEffect, useState } from "react";
import { api, pretty, resource } from "../model/client";
import type { PublicationResult, Version, VersionModel } from "../model/types";
import { VersionComparison } from "./VersionComparison";

type Props = {
  expanded?: boolean;
  graph: string;
  refresh: number;
  disabled: boolean;
  onCheck: (id: string) => void;
  onRetry: (value: PublicationResult) => void;
  onRestore: (value: VersionModel) => void;
};
type Versions = {
  currentVersion: Version;
  versions: { version: Version; current: boolean }[];
  nextBeforeVersion: Version | null;
};
/** 发布记录与映射历史分开读取，PREPARED 不当作已提交，也不自动重试。 */
export function PublicationHistory({
  expanded,
  graph,
  refresh,
  disabled,
  onCheck,
  onRetry,
  onRestore,
}: Props) {
  const [open, setOpen] = useState(false),
    [busy, setBusy] = useState(false),
    [error, setError] = useState("");
  const [records, setRecords] = useState<PublicationResult[]>([]),
    [after, setAfter] = useState<string | null>(null);
  const [versions, setVersions] = useState<Versions | null>(null),
    [lookup, setLookup] = useState(""),
    [preview, setPreview] = useState<VersionModel | null>(null);
  async function load(cursor?: string) {
    setBusy(true);
    setError("");
    try {
      const result = await api<{
        items: PublicationResult[];
        nextAfter: string | null;
      }>(
        resource(graph, "publications") +
          `?limit=20${cursor ? "&after=" + cursor : ""}`,
      );
      setRecords((old) => (cursor ? [...old, ...result.items] : result.items));
      setAfter(result.nextAfter);
    } catch (e) {
      setError((e as Error).message);
    } finally {
      setBusy(false);
    }
  }
  async function history(cursor?: Version) {
    setBusy(true);
    setError("");
    try {
      const value = await api<Versions>(
        `/graphs/${graph}/schema/versions?limit=20${cursor ? "&beforeVersion=" + cursor : ""}`,
      );
      setVersions((old) =>
        cursor && old
          ? { ...value, versions: [...old.versions, ...value.versions] }
          : value,
      );
    } catch (e) {
      setError((e as Error).message);
    } finally {
      setBusy(false);
    }
  }
  useEffect(() => {
    if (open) void load();
  }, [open, refresh, graph]);
  async function model(version: Version) {
    setBusy(true);
    setError("");
    try {
      setPreview(
        await api<VersionModel>(resource(graph, `versions/${version}/model`)),
      );
    } catch (e) {
      setError((e as Error).message);
    } finally {
      setBusy(false);
    }
  }
  return (
    <details
      open={expanded}
      className="panel publication-history"
      onToggle={(e) => setOpen(e.currentTarget.open)}
    >
      <summary hidden={expanded !== undefined}>发布恢复与模型历史</summary>
      <div hidden={!open}>
        <p className="subtle">
          按发布标识确认原提交；准备完成只代表已冻结模型。恢复历史模型后仍需保存并发布，才会生成新映射版本
        </p>
        <div className="inline">
          <input
            aria-label="查询发布标识"
            value={lookup}
            onChange={(e) => setLookup(e.target.value)}
            placeholder="publicationId"
          />
          <button
            disabled={disabled || busy || !lookup}
            onClick={() => onCheck(lookup)}
          >
            查询原提交
          </button>
          <button disabled={disabled || busy} onClick={() => void load()}>
            刷新发布记录
          </button>
          <button disabled={disabled || busy} onClick={() => void history()}>
            读取映射历史
          </button>
        </div>
        {error && (
          <p className="error" role="alert">
            {error}
          </p>
        )}
        {records.length > 0 && (
          <div className="table-scroll">
            <table>
              <thead>
                <tr>
                  <th>发布标识 / 模型修订</th>
                  <th>基准</th>
                  <th>结果</th>
                  <th>操作</th>
                </tr>
              </thead>
              <tbody>
                {records.map((record) => (
                  <tr key={record.publicationId}>
                    <td>
                      <code>{record.publicationId}</code>
                      <p className="subtle">
                        {record.modelRevision.slice(0, 16)}…
                      </p>
                    </td>
                    <td>{String(record.expectedVersion)}</td>
                    <td>
                      {record.status === "COMMITTED"
                        ? `已提交 version ${record.version}`
                        : "准备完成，未确认提交"}
                    </td>
                    <td>
                      <div className="actions">
                        <button
                          disabled={disabled || busy}
                          onClick={() => onCheck(record.publicationId)}
                        >
                          查询结果
                        </button>
                        <button
                          disabled={disabled || busy}
                          onClick={() => onRetry(record)}
                        >
                          按原标识重试
                        </button>
                        {record.version != null && (
                          <button
                            disabled={disabled || busy}
                            onClick={() => void model(record.version!)}
                          >
                            查看模型
                          </button>
                        )}
                      </div>
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
        {after && (
          <button disabled={busy || disabled} onClick={() => void load(after)}>
            更多发布记录
          </button>
        )}
        {versions && (
          <div className="version-list">
            {versions.versions.map((item) => (
              <button
                disabled={busy || disabled}
                key={String(item.version)}
                onClick={() => void model(item.version)}
              >
                version {String(item.version)}
                {item.current ? " · 当前" : ""}
              </button>
            ))}
            {versions.nextBeforeVersion != null && (
              <button
                disabled={busy || disabled}
                onClick={() => void history(versions.nextBeforeVersion!)}
              >
                更早版本
              </button>
            )}
          </div>
        )}
        {preview && (
          <div className="history-preview">
            <div className="panel-title">
              <h3>version {String(preview.version)} 模型</h3>
              <button
                disabled={disabled || busy}
                onClick={() => onRestore(preview)}
              >
                恢复为编辑草稿
              </button>
            </div>
            <p className="subtle">
              {preview.modelRevision
                ? `模型修订 ${preview.modelRevision}`
                : "此版本只有 Schema，使用基础显示信息"}
            </p>
            <pre>{pretty(preview.content)}</pre>
            <VersionComparison
              key={graph + ":" + String(preview.version)}
              graph={graph}
              before={preview.version}
              after={versions?.currentVersion ?? preview.version}
              disabled={disabled || busy}
            />
          </div>
        )}
      </div>
    </details>
  );
}
