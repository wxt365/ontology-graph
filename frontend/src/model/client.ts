import { decodeResponse } from "./response.mjs";
import { parse, stringify } from "lossless-json";
import type { Result } from "./types";
import { requestLimits, validateTimeout } from "./request-limits.mjs";
let authorization = "";
export function signIn(username: string, password: string) {
  const bytes = new TextEncoder().encode(`${username}:${password}`);
  authorization = `Basic ${btoa(String.fromCharCode(...bytes))}`;
}
export function signOut() {
  authorization = "";
}
export class ApiError extends Error {
  constructor(
    public status: number,
    public code: string,
    message: string,
  ) {
    super(message);
  }
}
// 传输期限只结束浏览器等待，不改变服务端查询期限，也不表示查询已经取消。
const transportLimits = requestLimits(import.meta.env);
export const REQUEST_TIMEOUT_MS = transportLimits.requestTimeoutMs;
export const CONTROL_TIMEOUT_MS = transportLimits.controlTimeoutMs;
type ApiOptions = {
  executionId?: string;
  executionInstance?: string;
  timeoutMs?: number;
  signal?: AbortSignal;
  onCursor?: (cursor: string | null) => void;
};
// 统一处理超时、Abort、JSON解析和成功响应合同；调用方不直接断言unknown为业务结果。
export async function api<T>(
  path: string,
  body?: unknown,
  method = body === undefined ? "GET" : "PUT",
  options?: ApiOptions,
): Promise<T> {
  const timeoutMs = options?.timeoutMs ?? REQUEST_TIMEOUT_MS;
  validateTimeout(timeoutMs, "请求传输期限");
  const controller = new AbortController();
  const abort = () => controller.abort(options?.signal?.reason);
  if (options?.signal?.aborted) abort();
  else options?.signal?.addEventListener("abort", abort, { once: true });
  const timer = setTimeout(
    () =>
      controller.abort(
        new ApiError(
          0,
          "REQUEST_TIMEOUT",
          "响应等待已超时，服务端执行结果可能未知，请按原标识读取状态，不会自动重试",
        ),
      ),
    timeoutMs,
  );
  try {
    const response = await fetch(path, {
      method,
      credentials: "omit",
      cache: "no-store",
      redirect: "error",
      signal: controller.signal,
      headers: {
        ...(authorization ? { Authorization: authorization } : {}),
        ...(body === undefined ? {} : { "Content-Type": "application/json" }),
        ...(options?.executionId
          ? { "X-Ontograph-Execution-Id": options.executionId }
          : {}),
        ...(options?.executionInstance
          ? { "X-Ontograph-Execution-Instance": options.executionInstance }
          : {}),
      },
      body: body === undefined ? undefined : stringify(body),
    });
    const text = await response.text();
    let value: unknown;
    try {
      value = parse(text);
    } catch {
      if ([502, 503, 504].includes(response.status)) {
        throw new ApiError(
          response.status,
          "NETWORK_UNAVAILABLE",
          "无法连接工作台服务，请确认后端已启动并检查网络连接",
        );
      }
      throw new ApiError(
        response.status,
        "INVALID_RESPONSE",
        `响应不是 JSON（HTTP ${response.status}）`,
      );
    }
    if (!response.ok) {
      const error =
        value && typeof value === "object"
          ? (value as Record<string, unknown>)
          : {};
      throw new ApiError(
        response.status,
        typeof error.code === "string" ? error.code : "HTTP_ERROR",
        typeof error.message === "string"
          ? error.message
          : `HTTP ${response.status}`,
      );
    }
    try {
      const result = decodeResponse(path, value, method) as T;
      options?.onCursor?.(response.headers.get("X-Ontograph-Next-Cursor"));
      return result;
    } catch (error) {
      throw new ApiError(
        response.status,
        "INVALID_RESPONSE",
        error instanceof Error ? error.message : "响应字段不符合接口合同",
      );
    }
  } catch (error) {
    if (controller.signal.aborted) {
      if (controller.signal.reason instanceof ApiError)
        throw controller.signal.reason;
      throw new ApiError(
        0,
        "RESPONSE_WAIT_ENDED",
        "已结束响应等待；服务端执行状态仍须按原标识核实",
      );
    }
    if (error instanceof TypeError) {
      throw new ApiError(
        0,
        "NETWORK_UNAVAILABLE",
        "无法连接工作台服务，请确认后端已启动并检查网络连接",
      );
    }
    throw error;
  } finally {
    clearTimeout(timer);
    options?.signal?.removeEventListener("abort", abort);
  }
}
export function parameters(text: string): Record<string, unknown> {
  const value = parse(text);
  if (!value || typeof value !== "object" || Array.isArray(value))
    throw new Error("参数必须是 JSON 对象");
  return value as Record<string, unknown>;
}
export async function query(
  graph: string,
  cypher: string,
  text: string,
): Promise<Result> {
  return api<Result>(
    `/graphs/${encodeURIComponent(graph)}/query`,
    { cypher, parameters: parameters(text) },
    "POST",
  );
}
export function pretty(value: unknown): string {
  return stringify(value, null, 2) ?? "null";
}
export function display(value: unknown): string {
  return typeof value === "string" ? value : pretty(value);
}
export const resource = (graph: string, kind: string) =>
  `/workbench/api/graphs/${encodeURIComponent(graph)}/${kind}`;
