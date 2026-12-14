import { useEffect, useState } from "react";
import { parse } from "lossless-json";
import { api, pretty, resource } from "../model/client";
import type { Document, Draft, Version, Mapping } from "../model/types";
import { ResultGraph, ResultTable } from "./Results";

type Reference = {
  draftRevision: Version;
  modelRevision: string;
  baseVersion: Version;
};
type Issue = { path: string; code: string; message: string };
type Property = {
  name: string;
  column: string;
  expectedType: string;
  actualType: string;
  status: string;
};
type Validation = Reference & {
  report: {
    valid: boolean;
    checkedAt: string;
    elapsedMs: Version;
    issues: Issue[];
    elements: {
      target: string;
      label: string;
      path: string;
      structure: string;
      mapping: string;
      properties: Property[];
      issues: Issue[];
    }[];
  };
};
type Preview = Reference & {
  target: "VERTEX" | "EDGE";
  label: string;
  limit: Version;
  mapping: Mapping;
  columns: string[];
  rows: unknown[][];
  truncated: boolean;
};
type Quality = Reference & {
  checkedAt: string;
  options: unknown;
  report: {
    complete: boolean;
    valid: boolean | null;
    elapsedMs: Version;
    plannedChecks: Version;
    completedChecks: Version;
    checks: {
      target: string;
      label: string;
      rule: string;
      status: string;
      violations: Version | null;
      examples: unknown[];
      examplesTruncated: boolean;
      errorCode: string | null;
    }[];
  };
};
type Props = {
  expanded?: boolean;
  graph: string;
  value: Draft;
  revision: Version;
  dirty: boolean;
  disabled: boolean;
  onRun: (work: (document: Document<Draft>) => Promise<void>) => Promise<void>;
};
/** 所有结果带冻结修订；编辑或保存新修订后保留旧报告并明确标为对照结果。 */
export function DraftReview({
  expanded,
  graph,
  value,
  revision,
  dirty,
  disabled,
  onRun,
}: Props) {
  const [open, setOpen] = useState(false),
    [busy, setBusy] = useState(false),
    [error, setError] = useState("");
  const [validation, setValidation] = useState<Validation | null>(null),
    [preview, setPreview] = useState<Preview | null>(null),
    [quality, setQuality] = useState<Quality | null>(null);
  const [target, setTarget] = useState<"VERTEX" | "EDGE">("VERTEX"),
    [label, setLabel] = useState(""),
    [limit, setLimit] = useState(20),
    [view, setView] = useState("graph");
  const [options, setOptions] = useState(
    '{"timeoutMs":5000,"maxExamples":5,"maxChecks":128}',
  );
  const labels = Object.keys(
    target === "VERTEX" ? value.schema.vertices : value.schema.edges,
  );
  useEffect(() => {
    if (!labels.includes(label)) setLabel(labels[0] ?? "");
  }, [labels.join("|"), target]);
  function reference(result: Reference) {
    return (
      <div className="subtle">
        草稿 revision {String(result.draftRevision)} · 基准 version{" "}
        {String(result.baseVersion)} · 模型 {result.modelRevision.slice(0, 16)}…
        {(dirty || String(result.draftRevision) !== String(revision)) && (
          <strong className="stale"> · 当前编辑已变化，此结果仅供对照</strong>
        )}
      </div>
    );
  }
  async function run(kind: "validate" | "preview" | "quality") {
    setBusy(true);
    setError("");
    try {
      let selected: unknown;
      if (kind === "quality") {
        selected = parse(options);
        if (
          selected == null ||
          typeof selected !== "object" ||
          Array.isArray(selected)
        )
          throw new Error("质量选项必须为 JSON 对象");
      }
      await onRun(async (document) => {
        const path = resource(graph, `draft/${kind}`),
          base = { draftRevision: document.revision };
        if (kind === "validate")
          setValidation(await api<Validation>(path, base, "POST"));
        else if (kind === "preview")
          setPreview(
            await api<Preview>(path, { ...base, target, label, limit }, "POST"),
          );
        else
          setQuality(
            await api<Quality>(path, { ...base, options: selected }, "POST"),
          );
      });
    } catch (e) {
      setError((e as Error).message + "；本地编辑已保留，此操作没有发布映射");
    } finally {
      setBusy(false);
    }
  }
  async function loadReports() {
    setBusy(true);
    setError("");
    try {
      const stored = await api<{
        validation: Validation | null;
        quality: Quality | null;
      }>(resource(graph, `draft/review?draftRevision=${revision}`));
      setValidation(stored.validation);
      setQuality(stored.quality);
    } catch (e) {
      setError((e as Error).message);
    } finally {
      setBusy(false);
    }
  }
  const locked = disabled || busy;
  return (
    <details
      open={expanded}
      className="panel draft-review"
      onToggle={(e) => setOpen(e.currentTarget.open)}
    >
      <summary hidden={expanded !== undefined}>
        草稿校验、样例与数据质量
      </summary>
      <div hidden={!open}>
        <p className="subtle">
          未保存编辑会先保存为新修订。操作不发布；发布时仍会重新校验 Doris
          元数据和期望类型
        </p>
        <div className="actions">
          <button disabled={locked} onClick={() => void run("validate")}>
            校验草稿
          </button>
          <button
            disabled={locked || String(revision) === "0"}
            onClick={() => void loadReports()}
          >
            读取已保存报告
          </button>
        </div>
        {error && (
          <p role="alert" className="error">
            {error}
          </p>
        )}
        {validation && (
          <section className="draft-diagnostic" aria-label="草稿校验报告">
            {reference(validation)}
            <p className={validation.report.valid ? "notice" : "error"}>
              草稿校验{validation.report.valid ? "通过" : "未通过"} ·{" "}
              {validation.report.checkedAt}
            </p>
            {validation.report.issues.map((issue, i) => (
              <p className="error" key={i}>
                {issue.path} · {issue.message}
              </p>
            ))}
            <div className="table-scroll">
              <table>
                <thead>
                  <tr>
                    <th>元素</th>
                    <th>结构 / 物理映射</th>
                    <th>属性期望与 Doris 类型</th>
                    <th>问题</th>
                  </tr>
                </thead>
                <tbody>
                  {validation.report.elements.map((element) => (
                    <tr key={element.target + ":" + element.label}>
                      <td>
                        <code>{element.path}</code>
                      </td>
                      <td>
                        {element.structure === "PASSED"
                          ? "结构通过"
                          : "结构未通过"}{" "}
                        /{" "}
                        {element.mapping === "PASSED"
                          ? "映射通过"
                          : element.mapping === "SKIPPED"
                            ? "映射未检查"
                            : "映射未通过"}
                      </td>
                      <td>
                        {element.properties.map((property) => (
                          <div key={property.name}>
                            <code>{property.name}</code> ·{" "}
                            {property.expectedType === "unknown"
                              ? "未声明"
                              : property.expectedType}{" "}
                            → {property.actualType}
                            {property.status === "MISMATCH" ? " · 不兼容" : ""}
                          </div>
                        ))}
                      </td>
                      <td>
                        {element.issues.map((issue, i) => (
                          <p key={i}>
                            {issue.path} · {issue.message}
                          </p>
                        ))}
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          </section>
        )}
        <p className="subtle">
          样例只校验所选元素及端点、共享身份依赖，其他未完成映射不阻止该样例
        </p>
        <div className="preview-options">
          <label>
            样例对象
            <select
              aria-label="样例对象"
              value={target}
              disabled={locked}
              onChange={(e) => setTarget(e.target.value as typeof target)}
            >
              <option value="VERTEX">顶点</option>
              <option value="EDGE">边及端点</option>
            </select>
          </label>
          <label>
            样例标签
            <select
              aria-label="样例标签"
              value={label}
              disabled={locked}
              onChange={(e) => setLabel(e.target.value)}
            >
              <option value="">请选择</option>
              {labels.map((name) => (
                <option key={name}>{name}</option>
              ))}
            </select>
          </label>
          <label>
            样例上限
            <input
              aria-label="样例上限"
              type="number"
              min={1}
              max={100}
              value={limit}
              disabled={locked}
              onChange={(e) => setLimit(Number(e.target.value))}
            />
          </label>
          <button
            disabled={
              locked ||
              !labels.includes(label) ||
              !Number.isInteger(limit) ||
              limit < 1 ||
              limit > 100
            }
            onClick={() => void run("preview")}
          >
            预览样例
          </button>
        </div>
        {preview && (
          <section aria-label="草稿样例预览" className="draft-sample">
            {reference(preview)}
            <p className="subtle">
              {preview.target === "VERTEX" ? "顶点" : "边及端点"}{" "}
              {preview.label} · {preview.rows.length} 条样例 · 上限{" "}
              {String(preview.limit)}
              {preview.truncated ? " · 样例已截断" : ""} ·
              样例不提供稳定顺序或后续页
            </p>
            <div className="tabs">
              {[
                ["graph", "样例实例图"],
                ["table", "样例表格"],
                ["mapping", "映射来源"],
              ].map(([key, title]) => (
                <button
                  className={view === key ? "selected" : ""}
                  key={key}
                  onClick={() => setView(key)}
                >
                  {title}
                </button>
              ))}
            </div>
            {view === "graph" ? (
              <ResultGraph result={preview} />
            ) : view === "table" ? (
              <ResultTable result={preview} />
            ) : (
              <pre>{pretty(preview.mapping)}</pre>
            )}
          </section>
        )}
        <h3>显式数据质量检查</h3>
        <p className="subtle">
          检查执行完整计数。返回样例数量不限制扫描量；基数和枚举成员约束不在当前检查规则中
        </p>
        <label>
          质量检查范围与预算 JSON
          <textarea
            aria-label="质量检查范围与预算 JSON"
            className="code parameters"
            value={options}
            disabled={locked}
            onChange={(e) => setOptions(e.target.value)}
          />
        </label>
        <button disabled={locked} onClick={() => void run("quality")}>
          检查草稿数据质量
        </button>
        {quality && (
          <section className="draft-diagnostic" aria-label="草稿质量报告">
            {reference(quality)}
            <p
              className={
                String(quality.report.plannedChecks) === "0"
                  ? "subtle"
                  : quality.report.complete && quality.report.valid
                    ? "notice"
                    : "error"
              }
            >
              {String(quality.report.plannedChecks) === "0"
                ? "未执行数据检查"
                : !quality.report.complete
                  ? "质量检查未完成"
                  : quality.report.valid
                    ? "所选质量规则通过"
                    : "发现数据质量问题"}{" "}
              · 完成 {String(quality.report.completedChecks)} /{" "}
              {String(quality.report.plannedChecks)} · {quality.checkedAt}
            </p>
            <details>
              <summary>本次检查的范围与预算</summary>
              <pre>{pretty(quality.options)}</pre>
            </details>
            <div className="table-scroll">
              <table>
                <thead>
                  <tr>
                    <th>元素</th>
                    <th>规则</th>
                    <th>状态</th>
                    <th>问题数量</th>
                    <th>样例 / 错误</th>
                  </tr>
                </thead>
                <tbody>
                  {quality.report.checks.map((check, i) => (
                    <tr key={i}>
                      <td>
                        {check.target} {check.label}
                      </td>
                      <td>{check.rule}</td>
                      <td>{check.status}</td>
                      <td>
                        {check.violations == null
                          ? "未完成"
                          : String(check.violations)}
                      </td>
                      <td>
                        {check.errorCode || ""}
                        <pre>{pretty(check.examples)}</pre>
                        {check.examplesTruncated ? "样例已截断" : ""}
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          </section>
        )}
      </div>
    </details>
  );
}
