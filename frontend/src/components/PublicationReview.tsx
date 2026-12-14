import { useState } from "react";
import { pretty } from "../model/client";
import type {
  PublicationReview as Review,
  PublicationChange,
} from "../model/types";

/** 确认的是原冻结修订与资产快照；不因页面后来编辑而悄悄更换发布内容。 */
export function PublicationReview({
  value,
  disabled,
  changed,
  onConfirm,
}: {
  value: Review;
  disabled: boolean;
  changed: boolean;
  onConfirm: (ack: boolean) => void;
}) {
  const [ack, setAck] = useState(false);
  const report = value.report;
  function differences(items: PublicationChange[]) {
    return (
      <div className="table-scroll">
        <table>
          <thead>
            <tr>
              <th>位置 / 分类</th>
              <th>变更</th>
              <th>原值</th>
              <th>候选值</th>
            </tr>
          </thead>
          <tbody>
            {items.map((item, i) => (
              <tr key={i}>
                <td>
                  {item.path}
                  <br />
                  {item.category}
                  {item.risky ? " · 需核对" : ""}
                </td>
                <td>{item.operation}</td>
                <td>
                  <pre>{pretty(item.before)}</pre>
                </td>
                <td>
                  <pre>{pretty(item.after)}</pre>
                </td>
              </tr>
            ))}
          </tbody>
        </table>
        {!items.length && <p>无差异</p>}
      </div>
    );
  }
  return (
    <section
      aria-busy={disabled}
      className="panel publication-review"
      aria-label="发布差异与资产影响确认"
    >
      <h2>发布差异与资产影响确认</h2>
      <p className="subtle">
        冻结模型 {report.modelRevision.slice(0, 16)}… · 草稿 revision{" "}
        {String(report.draftRevision)} · 基准 version{" "}
        {String(report.expectedVersion)} · 当前 version{" "}
        {String(report.currentVersion)} · {report.reviewedAt}
      </p>
      {changed && (
        <p className="error">
          当前编辑与冻结修订不同；确认仍提交此冻结修订，本地新编辑会保留
        </p>
      )}
      <p className={report.canCommit ? "notice" : "error"}>
        {report.canCommit
          ? "报告完整，可确认提交"
          : "不可提交，请处理校验或版本冲突后重新检查"}{" "}
        · 查询修订 {report.assets.length} · 相关卡片 {report.cards.length}
      </p>
      <p className="subtle">
        技术名称变更按删除和新增列出，不自动推断改名。不会执行查询或数据质量扫描；提交仍重新校验元数据与资产快照
      </p>
      {differences(report.changes)}
      {report.externalChanges.length > 0 && (
        <details open>
          <summary>基准到当前版本的外部变化</summary>
          {differences(report.externalChanges)}
        </details>
      )}
      <details>
        <summary>候选模型校验和原生列类型</summary>
        <pre>
          {pretty({
            validation: report.validation,
            columnTypes: report.columnTypes,
          })}
        </pre>
      </details>
      <details open={report.assets.some((a) => a.candidateStatus !== "READY")}>
        <summary>保存查询及全部历史修订影响</summary>
        <div className="table-scroll">
          <table>
            <thead>
              <tr>
                <th>查询 / 修订</th>
                <th>当前 → 候选</th>
                <th>说明</th>
                <th>引用差异</th>
              </tr>
            </thead>
            <tbody>
              {report.assets.map((item) => (
                <tr key={item.queryId + ":" + String(item.revision)}>
                  <td>
                    {item.name} · {String(item.revision)}
                    <br />
                    <code>{item.queryId}</code>
                  </td>
                  <td>
                    {item.currentStatus} → {item.candidateStatus}
                  </td>
                  <td>{item.reason}</td>
                  <td>
                    <pre>{pretty(item.changes)}</pre>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      </details>
      <details open={report.cards.some((c) => c.candidateStatus !== "READY")}>
        <summary>看板卡片影响</summary>
        <div className="table-scroll">
          <table>
            <thead>
              <tr>
                <th>看板 / 卡片</th>
                <th>固定查询修订</th>
                <th>当前 → 候选</th>
                <th>说明</th>
              </tr>
            </thead>
            <tbody>
              {report.cards.map((item) => (
                <tr
                  key={item.boardGraph + ":" + item.boardId + ":" + item.cardId}
                >
                  <td>
                    {item.boardGraph} / {item.boardId}
                    <br />
                    {item.title}
                  </td>
                  <td>
                    {item.queryId
                      ? `${item.queryId} · ${String(item.queryRevision)}`
                      : "独立查询"}
                  </td>
                  <td>
                    {item.currentStatus} → {item.candidateStatus}
                  </td>
                  <td>{item.reason}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      </details>
      {report.requiresAcknowledgement && (
        <label className="confirmation">
          <input
            type="checkbox"
            checked={ack}
            disabled={disabled}
            onChange={(e) => setAck(e.target.checked)}
          />
          已核对删除、身份变化和受影响资产，确认采用该修订
        </label>
      )}
      <button
        className="primary"
        disabled={
          disabled ||
          !report.canCommit ||
          (report.requiresAcknowledgement && !ack)
        }
        onClick={() => onConfirm(ack)}
      >
        确认发布此修订
      </button>
    </section>
  );
}
