import { useEffect, useState } from "react";
import { parse } from "lossless-json";
import { api, pretty, resource } from "../model/client";
import type {
  Card,
  CardInspection,
  Dashboard,
  Document,
  Result,
  UpgradePreview,
  Version,
} from "../model/types";
import { Results } from "./Results";
import {
  executionSource,
  effectiveParameters,
} from "../model/result-export.mjs";
import type { ExecutionSource } from "../model/types";
import { useExecutions } from "../model/useExecutions";
import { ExecutionControl } from "./ExecutionControl";

type Props = {
  graph: string;
  boardId: string;
  boardRevision: Version;
  card: Card;
  disabled: boolean;
  runtimeParameters: string;
  onBusy: (busy: boolean) => void;
  review?: CardInspection;
  onDocument: (document: Document<Dashboard>) => void;
};
/** 候选试跑与实际采用分别操作；服务器负责条件写入，页面不把本地改引用当作升级成功。 */
export function BoundCardPanel({
  graph,
  boardId,
  boardRevision,
  card,
  disabled,
  runtimeParameters,
  onBusy,
  review,
  onDocument,
}: Props) {
  const [inspection, setInspection] = useState<CardInspection | null>(
      review ?? null,
    ),
    [candidate, setCandidate] = useState(String(card.queryRevision)),
    [parameters, setParameters] = useState(card.parameters);
  const [preview, setPreview] = useState<UpgradePreview | null>(null),
    [trial, setTrial] = useState<Result | null>(null);
  const [busy, setBusy] = useState(false),
    [error, setError] = useState("");
  const [trialSource, setTrialSource] = useState<ExecutionSource | null>(null);
  const execution = useExecutions(graph);
  const path = resource(graph, `dashboards/${boardId}/cards/${card.id}`),
    locked = disabled || busy;
  useEffect(() => {
    setInspection(review ?? null);
  }, [review]);
  useEffect(() => {
    setPreview(null);
    setTrial(null);
    setInspection(review ?? null);
    setCandidate(String(card.queryRevision));
    setParameters(card.parameters);
  }, [String(boardRevision), card.queryId, String(card.queryRevision)]);
  function running(value: boolean) {
    setBusy(value);
    onBusy(value);
  }
  async function inspect() {
    running(true);
    setError("");
    try {
      const value = await api<CardInspection>(
        path + "/inspect",
        { parameters: runtimeParameters, expectedRevision: boardRevision },
        "POST",
      );
      setInspection(value);
      setCandidate(String(value.latestRevision));
    } catch (e) {
      setError((e as Error).message);
    } finally {
      running(false);
    }
  }
  async function confirm() {
    if (!inspection) return;
    running(true);
    setError("");
    try {
      onDocument(
        await api<Document<Dashboard>>(
          path + "/confirm",
          {
            expectedRevision: boardRevision,
            mappingVersion: inspection.query.mappingVersion,
            bindingDigest: inspection.query.bindingDigest,
            parameters: runtimeParameters,
          },
          "POST",
        ),
      );
    } catch (e) {
      setError(
        (e as Error).message + "；请重读看板和映射检查后处理，未覆盖并发编辑",
      );
    } finally {
      running(false);
    }
  }
  function revision() {
    if (!/^[1-9][0-9]{0,18}$/.test(candidate))
      throw new Error("候选修订必须为正整数");
    return parse(candidate) as Version;
  }
  async function prepare() {
    running(true);
    setError("");
    setTrial(null);
    try {
      setPreview(
        await api<UpgradePreview>(
          path + "/upgrade/preview",
          { expectedRevision: boardRevision, revision: revision(), parameters },
          "POST",
        ),
      );
    } catch (e) {
      setError((e as Error).message);
    } finally {
      running(false);
    }
  }
  async function useCandidate(adopt: boolean) {
    if (!preview) return;
    running(true);
    setError("");
    try {
      const body = {
        expectedRevision: preview.boardRevision,
        revision: preview.candidate.revision,
        parameters,
        mappingVersion: preview.inspection.mappingVersion,
        bindingDigest: preview.inspection.bindingDigest,
      };
      if (adopt) {
        onDocument(
          await api<Document<Dashboard>>(path + "/upgrade", body, "POST"),
        );
        setPreview(null);
        setTrial(null);
      } else {
        const startedAt = new Date().toISOString();
        const result = await execution.run(
          "trial",
          path + "/upgrade/trial",
          body,
        );
        setTrial(result);
        setTrialSource(
          executionSource(
            graph,
            preview.candidate.content.cypher,
            effectiveParameters(
              preview.candidate.content.parameters,
              parameters,
            ),
            { id: preview.candidate.id, revision: preview.candidate.revision },
            startedAt,
            new Date().toISOString(),
            {
              type: "CANDIDATE",
              boardId,
              boardRevision: preview.boardRevision,
              cardId: card.id,
            },
          ) as ExecutionSource,
        );
      }
    } catch (e) {
      setError(
        (e as Error).message +
          "；本地卡片及上次结果已保留，提交结果未知时请重读看板",
      );
    } finally {
      running(false);
    }
  }
  return (
    <details className="bound-card-panel">
      <summary>绑定查询修订与口径</summary>
      <p className="subtle">
        查询 {card.queryId} · 固定 revision {String(card.queryRevision)}
        。新修订不会自动替换当前卡片
      </p>
      {disabled && (
        <p className="subtle">
          请先保存看板配置并等待刷新结束，再检查、确认或升级
        </p>
      )}
      <button disabled={locked} onClick={() => void inspect()}>
        检查绑定与更新
      </button>
      {inspection && (
        <div aria-label="卡片口径检查">
          <p className={inspection.executable ? "notice" : "error"}>
            {inspection.query.status} ·{" "}
            {inspection.executable ? "可执行" : "暂停刷新"} · version{" "}
            {String(inspection.query.mappingVersion)}
            {inspection.confirmed ? " · 本卡片已确认当前口径" : ""}
          </p>
          {String(inspection.latestRevision) !== String(card.queryRevision) && (
            <p className="notice">
              可更新至 revision {String(inspection.latestRevision)}；当前仍固定
              revision {String(card.queryRevision)}
            </p>
          )}
          <details>
            <summary>本卡片旧绑定与当前绑定</summary>
            <pre>
              {pretty({
                previous: inspection.query.previous,
                current: inspection.query.current,
              })}
            </pre>
          </details>
          {inspection.query.status === "REVIEW_REQUIRED" &&
            !inspection.confirmed && (
              <button disabled={locked} onClick={() => void confirm()}>
                已核对本卡片口径并确认
              </button>
            )}
        </div>
      )}
      <label>
        候选查询修订
        <input
          aria-label={`候选修订 ${card.title}`}
          value={candidate}
          disabled={locked}
          onChange={(e) => {
            setCandidate(e.target.value);
            setPreview(null);
            setTrial(null);
          }}
          inputMode="numeric"
        />
      </label>
      <label>
        候选参数 JSON
        <textarea
          aria-label={`候选参数 ${card.title}`}
          className="code parameters"
          value={parameters}
          disabled={locked}
          onChange={(e) => {
            setParameters(e.target.value);
            setPreview(null);
            setTrial(null);
          }}
        />
      </label>
      <button disabled={locked} onClick={() => void prepare()}>
        预览候选修订
      </button>
      {preview && (
        <section aria-label="卡片候选修订">
          <p>
            当前 revision {String(preview.previous.revision)} → 候选 revision{" "}
            {String(preview.candidate.revision)} · {preview.inspection.status}
          </p>
          <details>
            <summary>当前与候选查询定义</summary>
            <pre>
              {pretty({
                previous: preview.previous.content,
                candidate: preview.candidate.content,
              })}
            </pre>
          </details>
          <p className="subtle">
            试跑不改变卡片；采用后会保存新的看板revision，并确认该候选的当前映射口径
          </p>
          <button
            disabled={locked || preview.inspection.status === "NEEDS_REPAIR"}
            onClick={() => void useCandidate(false)}
          >
            试跑候选修订
          </button>
          <button
            disabled={locked || preview.inspection.status === "NEEDS_REPAIR"}
            onClick={() => {
              if (
                window.confirm(
                  "已核对标题、含义及候选查询，采用此修订并保存看板？",
                )
              )
                void useCandidate(true);
            }}
          >
            明确采用候选修订
          </button>
          <ExecutionControl
            value={execution.views.trial}
            onStop={() => void execution.stop("trial")}
            onRefresh={() => void execution.refresh("trial")}
            onAbandon={() => execution.abandon("trial")}
          />
          {trial && (
            <Results result={trial} source={trialSource ?? undefined} />
          )}
        </section>
      )}
      {error && (
        <p role="alert" className="error">
          {error}
        </p>
      )}
    </details>
  );
}
