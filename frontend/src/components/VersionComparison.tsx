import { useEffect, useRef, useState } from "react";
import { api, pretty, resource } from "../model/client";
import type { PublicationChange, Version } from "../model/types";

type Comparison = {
  graph: string;
  beforeVersion: Version;
  afterVersion: Version;
  beforeModelRevision: string | null;
  afterModelRevision: string | null;
  changes: PublicationChange[];
};
/** 指定两个已提交版本做只读对照；结果按原版本展示，不将迟到响应绑定到新的选择。 */
export function VersionComparison({
  graph,
  before,
  after,
  disabled,
}: {
  graph: string;
  before: Version;
  after: Version;
  disabled: boolean;
}) {
  const [from, setFrom] = useState(String(before)),
    [to, setTo] = useState(String(after));
  const [busy, setBusy] = useState(false),
    [error, setError] = useState("");
  const [report, setReport] = useState<Comparison | null>(null),
    [page, setPage] = useState(0);
  const generation = useRef(0);
  useEffect(() => {
    generation.current++;
    setFrom(String(before));
    setTo(String(after));
    setReport(null);
    setError("");
    setBusy(false);
    setPage(0);
    return () => {
      generation.current++;
    };
  }, [graph, String(before), String(after)]);
  async function compare() {
    const token = ++generation.current;
    setBusy(true);
    setError("");
    try {
      if (!/^[1-9][0-9]{0,18}$/.test(from) || !/^[1-9][0-9]{0,18}$/.test(to))
        throw new Error("对照版本必须为正整数，最多19位");
      const value = await api<Comparison>(
        resource(
          graph,
          `versions/comparison?fromVersion=${encodeURIComponent(from)}&toVersion=${encodeURIComponent(to)}`,
        ),
      );
      if (token !== generation.current) return;
      if (
        value.graph !== graph ||
        String(value.beforeVersion) !== from ||
        String(value.afterVersion) !== to
      )
        throw new Error("对照响应与所选图或版本不一致");
      setReport(value);
      setPage(0);
    } catch (e) {
      if (token === generation.current)
        setError(
          `${(e as Error).message}${report ? "；上次对照仍保留，仅作参考" : ""}`,
        );
    } finally {
      if (token === generation.current) setBusy(false);
    }
  }
  return (
    <section className="version-comparison" aria-label="历史版本差异">
      <h3>历史模型与映射差异</h3>
      <p className="subtle">
        只读对照两个已提交版本。恢复为草稿后，仍需按完整发布流程检查资产影响。此处比较历史映射与模型声明，历史Doris原生类型及数据不在报告中。
      </p>
      <div className="inline">
        <label>
          基准版本
          <input
            aria-label="历史对照基准版本"
            inputMode="numeric"
            maxLength={19}
            disabled={disabled || busy}
            value={from}
            onChange={(e) => setFrom(e.target.value)}
          />
        </label>
        <label>
          目标版本
          <input
            aria-label="历史对照目标版本"
            inputMode="numeric"
            maxLength={19}
            disabled={disabled || busy}
            value={to}
            onChange={(e) => setTo(e.target.value)}
          />
        </label>
        <button disabled={disabled || busy} onClick={() => void compare()}>
          比较历史版本
        </button>
      </div>
      {busy && <p role="status">正在读取两个历史版本</p>}
      {error && (
        <p className="error" role="alert">
          {error}
        </p>
      )}
      {report && (
        <>
          <p>
            version {String(report.beforeVersion)} → version{" "}
            {String(report.afterVersion)} · 共 {report.changes.length} 项差异
          </p>
          <p className="subtle">
            基准模型 {report.beforeModelRevision ?? "仅Schema，未记录模型说明"}{" "}
            · 目标模型 {report.afterModelRevision ?? "仅Schema，未记录模型说明"}
          </p>
          {(from !== String(report.beforeVersion) ||
            to !== String(report.afterVersion)) && (
            <p className="notice">
              输入版本已改变，下面仍是上次读取的版本对照。
            </p>
          )}
          {report.changes.length === 0 ? (
            <p>两个版本的映射和模型声明无差异。</p>
          ) : (
            <>
              <div className="table-scroll">
                <table>
                  <thead>
                    <tr>
                      <th>位置 / 分类</th>
                      <th>变更</th>
                      <th>基准值</th>
                      <th>目标值</th>
                    </tr>
                  </thead>
                  <tbody>
                    {report.changes
                      .slice(page * 50, (page + 1) * 50)
                      .map((change, i) => (
                        <tr key={page * 50 + i}>
                          <td>
                            {change.path}
                            <br />
                            {change.category}
                            {change.risky ? " · 需核对" : ""}
                          </td>
                          <td>{change.operation}</td>
                          <td>
                            <pre>{pretty(change.before)}</pre>
                          </td>
                          <td>
                            <pre>{pretty(change.after)}</pre>
                          </td>
                        </tr>
                      ))}
                  </tbody>
                </table>
              </div>
              <div className="actions">
                <button
                  disabled={page === 0}
                  onClick={() => setPage((p) => p - 1)}
                >
                  上一页差异
                </button>
                <span>
                  第 {page + 1} / {Math.ceil(report.changes.length / 50)}{" "}
                  页，每页最多50项
                </span>
                <button
                  disabled={(page + 1) * 50 >= report.changes.length}
                  onClick={() => setPage((p) => p + 1)}
                >
                  下一页差异
                </button>
              </div>
            </>
          )}
        </>
      )}
    </section>
  );
}
