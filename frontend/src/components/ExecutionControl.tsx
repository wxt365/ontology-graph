import type { ExecutionView } from "../model/useExecutions";
import { ExecutionSummary } from "./ExecutionSummary";
/** 常态仅展示简要状态；异常恢复直接可见，技术标识和诊断按需打开。 */
export function ExecutionControl({
  value,
  onStop,
  onRefresh,
  onAbandon,
}: {
  value?: ExecutionView;
  onStop: () => void;
  onRefresh: () => void;
  onAbandon?: () => void;
}) {
  if (!value) return null;
  const canStop =
    value.active ||
    [
      "RUNNING",
      "CANCEL_REQUESTED",
      "RESERVED",
      "UNKNOWN",
      "SUBMITTED",
    ].includes(value.state);
  const needsRecovery = [
    "UNKNOWN",
    "CANCEL_UNCONFIRMED",
    "FAILED",
    "CANCEL_REQUESTED",
  ].includes(value.state);
  return (
    <div className="execution-control" aria-label="服务端执行状态">
      <p
        role="status"
        className={
          value.state === "UNKNOWN" || value.state === "CANCEL_UNCONFIRMED"
            ? "error"
            : "subtle"
        }
      >
        {value.message}
      </p>
      {canStop && <button onClick={onStop}>请求停止执行</button>}
      {needsRecovery && <button onClick={onRefresh}>读取执行状态</button>}
      {onAbandon &&
        ((!value.active && canStop) ||
          value.state === "UNKNOWN" ||
          (value.active && value.state === "SUCCEEDED")) && (
          <button onClick={onAbandon}>结束本次执行恢复</button>
        )}
      <details className="execution-details" key={`${value.graph}/${value.id}`}>
        <summary>执行详情</summary>
        <p className="subtle execution-id">执行 {value.id}</p>
        {!needsRecovery && <button onClick={onRefresh}>读取执行状态</button>}
        <ExecutionSummary
          key={`${value.graph}/${value.id}/${value.instanceId ?? ""}`}
          value={value}
        />
      </details>
    </div>
  );
}
