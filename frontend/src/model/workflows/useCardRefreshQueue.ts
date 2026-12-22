import { useEffect, useRef, useState } from "react";
import { api, parameters, resource } from "../client";
import { effectiveParameters, executionSource } from "../result-export.mjs";
import { useExecutions } from "../useExecutions";
import type {
  Card,
  Result,
  Version,
  CardInspection,
  ExecutionSource,
} from "../types";
import type { useDashboardDocument } from "./useDashboardDocument";

export type CardExecution = {
  busy?: boolean;
  result?: Result;
  error?: string;
  started?: string;
  completed?: string;
  review?: CardInspection;
  sourceRevision?: Version;
  source?: ExecutionSource;
};

/** 每批最多两个worker；停止只阻止后续提交，在途取消仍走执行账本。 */
export function useCardRefreshQueue(
  graph: string,
  document: ReturnType<typeof useDashboardDocument>,
  overrides: Record<string, string>,
) {
  const { board, boardId, revision, dirty, setNotice } = document;
  const [status, setStatus] = useState<Record<string, CardExecution>>({});
  const [running, setRunning] = useState(false);
  // generation使停止或切图让旧worker失效；停止只阻止后续提交，不伪造在途结果。
  const generation = useRef(0),
    stopRefresh = useRef(false);
  const executionControl = useExecutions(graph);
  function reset() {
    generation.current++;
    stopRefresh.current = true;
    setRunning(false);
    setStatus({});
  }
  function stop() {
    stopRefresh.current = true;
    for (const [id, state] of Object.entries(executionControl.views))
      if (state.active) void executionControl.stop(id);
  }
  useEffect(
    () => () => {
      generation.current++;
      stopRefresh.current = true;
    },
    [graph],
  );
  /** 两个worker共享游标，绑定卡片先检查修订和口径再执行。 */
  async function refresh(cards = board.cards) {
    const token = ++generation.current;
    setRunning(true);
    stopRefresh.current = false;
    setNotice("");
    let position = 0,
      success = 0,
      failed = 0,
      waiting = 0,
      repairs = 0;
    // 每张卡片最多被取出一次；worker不持有跨请求锁。
    async function worker() {
      while (
        position < cards.length &&
        token === generation.current &&
        !stopRefresh.current
      ) {
        const card = cards[position++];
        const startedAt = new Date().toISOString();
        setStatus((s) => ({
          ...s,
          [card.id]: {
            ...s[card.id],
            busy: true,
            error: undefined,
            started: new Date().toLocaleTimeString(),
          },
        }));
        try {
          let result: Result;
          let context: {
            cypher: string;
            parameters: Record<string, unknown>;
            query: { id: string; revision: Version } | null;
          };
          if (card.queryId) {
            if (dirty)
              throw new Error("请先保存看板配置，再刷新绑定查询的卡片");
            const path = resource(
              graph,
              `dashboards/${boardId}/cards/${card.id}`,
            );
            const body = {
              parameters: overrides[card.id] ?? "{}",
              expectedRevision: revision,
            };
            const review = await api<CardInspection>(
              path + "/inspect",
              body,
              "POST",
            );
            if (token !== generation.current) return;
            setStatus((s) => ({ ...s, [card.id]: { ...s[card.id], review } }));
            if (!review.executable) {
              if (review.query.status === "NEEDS_REPAIR") repairs++;
              else waiting++;
              setStatus((s) => ({
                ...s,
                [card.id]: {
                  ...s[card.id],
                  busy: false,
                  error:
                    review.query.status === "NEEDS_REPAIR"
                      ? "查询需要修复"
                      : "待确认口径，已暂停刷新",
                },
              }));
              continue;
            }
            context = {
              cypher: review.content.cypher,
              parameters: effectiveParameters(
                review.content.parameters,
                card.parameters,
                overrides[card.id] ?? "{}",
              ),
              query: { id: card.queryId, revision: card.queryRevision! },
            };
            if (stopRefresh.current) {
              setStatus((s) => ({
                ...s,
                [card.id]: {
                  ...s[card.id],
                  busy: false,
                  error: "本次刷新已停止，此卡片尚未提交执行",
                },
              }));
              break;
            }
            result = await executionControl.run(
              card.id,
              path + "/execute",
              body,
            );
          } else {
            if (stopRefresh.current) {
              setStatus((s) => ({
                ...s,
                [card.id]: {
                  ...s[card.id],
                  busy: false,
                  error: "本次刷新已停止，此卡片尚未提交执行",
                },
              }));
              break;
            }
            const values = {
              ...parameters(card.parameters),
              ...parameters(overrides[card.id] ?? "{}"),
            };
            result = await executionControl.run(
              card.id,
              `/graphs/${card.graph}/query`,
              { cypher: card.cypher!, parameters: values },
              card.graph,
            );
            context = { cypher: card.cypher!, parameters: values, query: null };
          }
          if (token !== generation.current) return;
          success++;
          setStatus((s) => ({
            ...s,
            [card.id]: {
              ...s[card.id],
              busy: false,
              result,
              sourceRevision: card.queryRevision,
              source: executionSource(
                card.graph,
                context.cypher,
                context.parameters,
                context.query,
                startedAt,
                new Date().toISOString(),
                {
                  type: "CARD",
                  boardId,
                  boardRevision: revision,
                  cardId: card.id,
                },
              ) as ExecutionSource,
              completed: new Date().toLocaleTimeString(),
            },
          }));
        } catch (e) {
          if (token !== generation.current) return;
          failed++;
          setStatus((s) => ({
            ...s,
            [card.id]: {
              ...s[card.id],
              busy: false,
              error: (e as Error).message,
            },
          }));
        }
      }
    }
    await Promise.all([worker(), worker()]);
    if (token === generation.current) {
      setRunning(false);
      setNotice(
        `刷新完成 · 成功 ${success} · 失败 ${failed}${waiting ? ` · 待确认 ${waiting}` : ""}${repairs ? ` · 待修复 ${repairs}` : ""}${stopRefresh.current ? " · 已停止提交后续卡片，请核对各执行状态" : ""}`,
      );
    }
  }

  return { status, setStatus, running, refresh, reset, stop, executionControl };
}
