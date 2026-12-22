import { useEffect, useRef, useState } from "react";
import { api, ApiError, CONTROL_TIMEOUT_MS, resource } from "./client";
import { randomId } from "./ids.mjs";
import {
  assertExecutionStatus,
  mergeExecutionObservation,
  terminalExecutionStates as terminal,
} from "./execution-state.mjs";
import type { ExecutionState, ExecutionStatus, Result } from "./types";
export type { ExecutionStatus } from "./types";
export type ExecutionView = {
  id: string;
  graph: string;
  path: string;
  state: ExecutionState | "PREPARING" | "SUBMITTED" | "UNKNOWN";
  message: string;
  instanceId?: string;
  active: boolean;
};
export type TrackedCall = (path: string, body: unknown) => Promise<Result>;
/**
 * 浏览器侧执行账本：sequence丢弃乱序响应，transport只控制等待，
 * server才代表服务端证据；二者不能混为“已取消”。
 */
type Entry = {
  view: ExecutionView;
  graph: string;
  stop: boolean;
  released: boolean;
  instance?: string;
  checking: boolean;
  server?: ExecutionStatus;
  sequence: number;
  appliedSequence: number;
  transport: AbortController;
};
const messages: Record<ExecutionState, string> = {
  RESERVED: "服务端已预留，尚未开始执行",
  RUNNING: "服务端执行中",
  CANCEL_REQUESTED: "已请求停止，等待服务端确认",
  SUCCEEDED: "服务端已成功结束",
  FAILED: "服务端执行失败",
  CANCELLED: "服务端已确认本地执行停止并结束资源作用域",
  CANCEL_UNCONFIRMED:
    "本地执行已结束，但JDBC取消或资源关闭失败，停止状态未完全确认",
  EXPIRED: "预留已过期，此标识不会再执行",
};

/** 保存服务端证据与有界传输；结束响应等待不会代替服务端取消。 */
export function useExecutions(graph: string) {
  const [views, setViews] = useState<Record<string, ExecutionView>>({});
  const entries = useRef(new Map<string, Entry>()),
    mounted = useRef(true);
  function update(slot: string, entry: Entry, patch: Partial<ExecutionView>) {
    entry.view = { ...entry.view, ...patch };
    if (mounted.current && entries.current.get(slot) === entry)
      setViews((old) => ({ ...old, [slot]: entry.view }));
  }
  function statusPath(entry: Entry) {
    return resource(entry.graph, `executions/${entry.view.id}`);
  }
  function apply(
    slot: string,
    entry: Entry,
    observation: unknown,
    sequence: number,
  ) {
    const value = assertExecutionStatus(observation);
    if (
      value.id !== entry.view.id ||
      value.graph !== entry.graph ||
      value.path !== entry.view.path ||
      !value.instanceId ||
      (entry.instance && entry.instance !== value.instanceId)
    )
      throw new Error("执行响应的标识、图、路径或服务实例不一致");
    const accepted = mergeExecutionObservation(
      entry.server,
      value,
      sequence,
      entry.appliedSequence,
    );
    const fresh =
      accepted === value ||
      (terminal.has(accepted.state) &&
        value.state === accepted.state &&
        sequence >= entry.appliedSequence);
    if (fresh)
      entry.appliedSequence = Math.max(sequence, entry.appliedSequence);
    entry.server = accepted;
    entry.instance = accepted.instanceId;
    if (fresh)
      update(slot, entry, {
        state: accepted.state,
        message: messages[accepted.state],
        instanceId: accepted.instanceId,
      });
    // 成功结果仍保留正常的接收机会；取消/失败已结束时，不再被悬挂的数据响应拖住页面。
    if (terminal.has(accepted.state) && accepted.state !== "SUCCEEDED")
      entry.transport.abort(
        new ApiError(
          409,
          accepted.errorCode ?? "EXECUTION_ENDED",
          messages[accepted.state],
        ),
      );
    return accepted;
  }
  function observationFailed(
    slot: string,
    entry: Entry,
    sequence: number,
    message: string,
  ) {
    if (entry.server && terminal.has(entry.server.state)) {
      update(slot, entry, {
        message: `${messages[entry.server.state]}；${message}，原终态证据保留`,
      });
      return entry.server;
    }
    if (sequence < entry.appliedSequence || entry.released)
      return entry.server ?? null;
    entry.appliedSequence = sequence;
    update(slot, entry, { state: "UNKNOWN", message });
    return null;
  }
  async function read(slot: string, entry: Entry, signal?: AbortSignal) {
    const sequence = ++entry.sequence;
    try {
      const value = await api<unknown>(statusPath(entry), undefined, "GET", {
        executionInstance: entry.instance,
        timeoutMs: CONTROL_TIMEOUT_MS,
        signal,
      });
      return apply(slot, entry, value, sequence);
    } catch (e) {
      return observationFailed(
        slot,
        entry,
        sequence,
        `执行结果未知：${(e as Error).message}；不能据此认定已取消`,
      );
    }
  }
  async function cancelEntry(slot: string, entry: Entry) {
    entry.stop = true;
    if (!entry.server || !terminal.has(entry.server.state))
      update(slot, entry, { message: "已请求停止，等待服务端确认" });
    const sequence = ++entry.sequence;
    try {
      const value = await api<unknown>(
        statusPath(entry) + "/cancel",
        {},
        "POST",
        { executionInstance: entry.instance, timeoutMs: CONTROL_TIMEOUT_MS },
      );
      apply(slot, entry, value, sequence);
    } catch (e) {
      observationFailed(
        slot,
        entry,
        sequence,
        `停止尚未确认：${(e as Error).message}；执行可能仍在进行`,
      );
    }
  }
  async function observe(slot: string, entry: Entry) {
    if (entry.checking) return;
    entry.checking = true;
    try {
      for (
        let i = 0;
        i < 20 && mounted.current && entries.current.get(slot) === entry;
        i++
      ) {
        const state = await read(slot, entry);
        if (!state || terminal.has(state.state)) return;
        await new Promise((resolve) => window.setTimeout(resolve, 500));
      }
    } finally {
      entry.checking = false;
    }
  }
  async function stop(slot: string) {
    const entry = entries.current.get(slot);
    if (!entry) return;
    await cancelEntry(slot, entry);
    if (mounted.current) void observe(slot, entry);
  }
  async function refresh(slot: string) {
    const entry = entries.current.get(slot);
    if (entry) await read(slot, entry);
  }
  function abandon(slot: string) {
    const entry = entries.current.get(slot);
    if (!entry) return;
    if (
      window.confirm("原执行可能仍在运行，确定结束本次页面恢复并允许新执行？")
    ) {
      entry.released = true;
      entry.stop = true;
      entry.transport.abort(
        new ApiError(
          0,
          "RESPONSE_WAIT_ENDED",
          "用户已结束响应等待，原执行不会自动重放",
        ),
      );
      update(slot, entry, {
        message:
          entry.view.message + "；用户已结束页面恢复，原执行未被认定为取消",
      });
    }
  }
  async function run<T = Result>(
    slot: string,
    path: string,
    body: unknown,
    targetGraph = graph,
    targetInstance?: string,
  ): Promise<T> {
    const prior = entries.current.get(slot);
    if (prior?.view.active) throw new Error("当前执行尚未结束");
    if (prior && !prior.released && !terminal.has(prior.view.state))
      throw new Error(
        "原执行结果尚未确认，请先读取状态、请求停止或明确结束本次页面恢复",
      );
    const entry: Entry = {
      graph: targetGraph,
      instance: targetInstance,
      view: {
        id: randomId(),
        graph: targetGraph,
        path,
        state: "PREPARING",
        message: "正在预留执行标识",
        active: true,
      },
      stop: false,
      released: false,
      checking: false,
      sequence: 0,
      appliedSequence: 0,
      transport: new AbortController(),
    };
    entries.current.set(slot, entry);
    update(slot, entry, {});
    let received = false;
    try {
      const sequence = ++entry.sequence;
      const reserved = await api<unknown>(statusPath(entry), { path }, "PUT", {
        executionInstance: targetInstance,
        signal: entry.transport.signal,
        timeoutMs: CONTROL_TIMEOUT_MS,
      });
      apply(slot, entry, reserved, sequence);
      if (entry.stop || entry.released || !mounted.current) {
        await cancelEntry(slot, entry);
        throw new ApiError(
          409,
          "QUERY_CANCELLED",
          "执行前已请求停止，请回读服务端状态",
        );
      }
      if (entry.server?.state !== "RESERVED")
        throw new ApiError(
          409,
          "EXECUTION_NOT_RUNNABLE",
          "原执行已结束或不能认领，请核对状态后使用新的标识",
        );
      update(slot, entry, {
        state: "SUBMITTED",
        message: "已发送执行请求，等待服务端返回",
      });
      const result = await api<T>(path, body, "POST", {
        executionId: entry.view.id,
        executionInstance: entry.instance,
        signal: entry.transport.signal,
      });
      received = true;
      const state =
        entry.server && terminal.has(entry.server.state)
          ? entry.server
          : await read(slot, entry, entry.transport.signal);
      if (state && state.state !== "SUCCEEDED")
        throw new Error("执行响应与服务端状态不一致，请核对原执行标识");
      if (!state)
        update(slot, entry, {
          message: "已收到成功结果，但状态回读失败；执行状态待核对",
        });
      return result;
    } catch (e) {
      const state = entry.released
        ? null
        : entry.server && terminal.has(entry.server.state)
          ? entry.server
          : await read(slot, entry, entry.transport.signal);
      if (state?.state === "SUCCEEDED" && !received)
        update(slot, entry, {
          message: "服务端已成功结束，但本次结果未收到；不会自动重新执行",
        });
      if (
        state &&
        ["RUNNING", "CANCEL_REQUESTED", "RESERVED"].includes(state.state)
      )
        void observe(slot, entry);
      throw e;
    } finally {
      update(slot, entry, { active: false });
    }
  }
  useEffect(() => {
    mounted.current = true;
    return () => {
      mounted.current = false;
      for (const [slot, entry] of entries.current)
        if (
          entry.view.active ||
          ["RUNNING", "CANCEL_REQUESTED", "RESERVED", "UNKNOWN"].includes(
            entry.view.state,
          )
        ) {
          entry.stop = true;
          void cancelEntry(slot, entry);
          entry.transport.abort();
        }
    };
  }, [graph]);
  return { views, run, stop, refresh, abandon };
}
