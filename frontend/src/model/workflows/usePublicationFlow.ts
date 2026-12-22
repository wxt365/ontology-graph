import { useReducer } from "react";
import { api, ApiError, pretty, resource } from "../client";
import { randomId } from "../ids.mjs";
import { sameJson } from "../equality.mjs";
import { edit } from "../history.mjs";
import {
  initialPublicationState,
  publicationTransition,
} from "./publication-state.mjs";
import type {
  Draft,
  Document,
  Published,
  Version,
  PublicationIntent,
  PublicationResult,
  ModelRevision,
  VersionModel,
  PublicationAttempt,
  PublicationReview as Review,
} from "../types";
import type { useDraftEditor } from "./useDraftEditor";

/** 发布只使用冻结修订及原publicationId；响应失败不会抹掉已确认的提交证据。 */
export function usePublicationFlow(
  graph: string,
  editor: ReturnType<typeof useDraftEditor>,
  onSaved: () => void,
) {
  const {
    value,
    revision,
    dirty,
    save,
    update,
    setHistory,
    setJsonText,
    setRevision,
    setSaved,
    setMessage,
    setFailure,
    setBusy,
    setMode,
    setSelected,
  } = editor;
  // UNKNOWN、PREPARED、COMMITTED代表不同证据，不能用按钮状态替代。
  const [state, dispatch] = useReducer(
    publicationTransition,
    initialPublicationState(),
  );
  const { attempt, review, refresh: publicationRefresh } = state;
  const clearReview = () => dispatch({ type: "clearReview" });
  const endRecovery = () => dispatch({ type: "endRecovery" });
  /** 先读发布记录，再读不可变模型；证据不完整时保留恢复状态。 */
  async function verifyPublication(id: string) {
    const result = await api<PublicationResult>(
      resource(graph, `publications/${id}`),
    );
    dispatch({ type: "observed", attempt: result });
    if (result.status !== "COMMITTED" || result.version == null)
      return { result, model: null };
    // 映射提交证据和对应不可变模型都可读后，才能显示完整发布成功。
    let model: ModelRevision;
    try {
      model = await api<ModelRevision>(
        resource(graph, `models/${result.modelRevision}`),
      );
    } catch (e) {
      throw new Error(
        `映射已发布为 version ${result.version}，模型记录待恢复：${(e as Error).message}`,
      );
    }
    if (
      model.id !== result.modelRevision ||
      String(model.content.baseVersion) !== String(result.expectedVersion)
    )
      throw new Error("模型修订与发布记录不一致");
    let currentVersion: Version | undefined;
    try {
      currentVersion = (await api<Published>(`/graphs/${graph}/schema`))
        .version;
    } catch (e) {
      setFailure(
        `原提交 version ${result.version} 已确认，但当前版本读取失败：${(e as Error).message}`,
      );
    }
    dispatch({
      type: "observed",
      attempt: {
        ...result,
        draftRevision: model.draftRevision,
        currentVersion,
      },
    });
    return { result, model };
  }
  async function syncDraft(
    result: PublicationResult,
    model: ModelRevision,
    source: Version,
  ) {
    const linked = { ...model.content, baseVersion: result.version! };
    try {
      const synced = await api<Document<Draft>>(resource(graph, "draft"), {
        expectedRevision: source,
        content: linked,
      });
      setHistory((h) => edit(h, linked));
      setJsonText(pretty(linked));
      setRevision(synced.revision);
      setSaved(pretty(linked));
      setMessage(
        `映射已发布 · version ${result.version} · 草稿 revision ${synced.revision} · 提交 ${result.publicationId}`,
      );
    } catch (e) {
      setFailure(
        `映射已发布为 version ${result.version}，对应模型已保存，但草稿同步失败：${(e as Error).message}。本地编辑已保留，可从发布历史恢复。`,
      );
    }
  }
  /** 发布失败保留publicationId，后续只恢复原冻结修订。 */
  async function action(publish: boolean) {
    if (
      publish &&
      attempt &&
      (attempt.status === "UNKNOWN" || attempt.status === "PREPARED")
    ) {
      setFailure(
        "存在尚未确认的发布，请先查询结果或按原标识重试；也可以明确结束本次恢复后开始新发布",
      );
      return;
    }
    if (publish) clearReview();
    setBusy(true);
    setFailure("");
    setMessage("");
    let current: PublicationAttempt | null = null;
    try {
      const document =
        publish && !dirty && String(revision) !== "0"
          ? { revision, content: value }
          : await save();
      if (!publish) {
        setMessage(`草稿已保存 · revision ${document.revision}`);
        return;
      }
      current = {
        publicationId: randomId(),
        draftRevision: document.revision,
        status: "UNKNOWN",
      };
      dispatch({ type: "track", attempt: current });
      const intent = await api<PublicationIntent>(
        resource(graph, `publications/${current.publicationId}/prepare`),
        { draftRevision: document.revision },
        "POST",
      );
      current = { ...intent, status: "PREPARED" };
      dispatch({ type: "prepared", intent });
      await prepareReview(intent.publicationId, intent.modelRevision);
    } catch (e) {
      if (current)
        dispatch({
          type: "failed",
          fallback: current,
          rejected:
            e instanceof ApiError && (e.status === 400 || e.status === 409),
        });
      setFailure(
        `${(e as Error).message}。本地编辑已保留${current ? `；发布标识 ${current.publicationId}，可查询原提交结果` : "，请核对草稿保存状态"}`,
      );
    } finally {
      setBusy(false);
      dispatch({ type: "refresh" });
    }
  }
  async function prepareReview(id: string, modelRevision: string) {
    clearReview();
    const value = await api<Review>(
      resource(graph, `publications/${id}/review`),
      { modelRevision },
      "POST",
    );
    dispatch({ type: "reviewed", review: value });
    if (!value.report.canCommit) {
      const issue =
        value.report.validation.issues[0]?.message ??
        value.report.validation.elements.flatMap((e) => e.issues)[0]?.message;
      setFailure(
        `${issue ?? "映射版本已变化，请核对基准与当前版本"}。本地编辑已保留`,
      );
    }
  }
  // 确认只对当前报告摘要有效；提交后仍按原标识回读。
  async function confirmReview(ack: boolean) {
    if (!review) return;
    setBusy(true);
    setFailure("");
    setMessage("");
    try {
      await api(
        resource(graph, `publications/${review.report.publicationId}`),
        {
          modelRevision: review.report.modelRevision,
          reviewDigest: review.digest,
          acknowledgeImpact: ack,
        },
        "POST",
      );
      const { result, model } = await verifyPublication(
        review.report.publicationId,
      );
      if (!model) throw new Error("发布尚未确认提交");
      if (
        String(revision) === String(model.draftRevision) &&
        sameJson(value, model.content)
      )
        await syncDraft(result, model, model.draftRevision);
      else
        setMessage(
          `已确认原提交 version ${result.version}，当前编辑已保留，可从发布历史恢复模型`,
        );
      clearReview();
      onSaved();
    } catch (e) {
      dispatch({
        type: "failed",
        rejected:
          e instanceof ApiError && (e.status === 400 || e.status === 409),
      });
      setFailure(
        `${(e as Error).message}。本地编辑已保留，保留原发布标识，请重读报告或查询原提交结果`,
      );
    } finally {
      setBusy(false);
      dispatch({ type: "refresh" });
    }
  }
  async function checkPublication(id: string) {
    setBusy(true);
    setFailure("");
    setMessage("");
    try {
      const { result, model } = await verifyPublication(id);
      setMessage(
        model
          ? `已确认原提交 version ${result.version}，模型修订可读取；当前草稿和本地编辑未覆盖`
          : "已准备不可变模型，但未确认提交；没有后台自动重试",
      );
    } catch (e) {
      setFailure(
        `${(e as Error).message}。未能完整确认原提交，保留标识 ${id} 继续恢复`,
      );
    } finally {
      setBusy(false);
      dispatch({ type: "refresh" });
    }
  }
  /** 重试不带入当前编辑或最新草稿。 */
  async function retryPublication(
    original: PublicationAttempt | PublicationResult,
  ) {
    if (
      !window.confirm(
        `按原发布标识 ${original.publicationId} 重试？只使用原冻结修订，不发布当前编辑。`,
      )
    )
      return;
    setBusy(true);
    setFailure("");
    setMessage("");
    dispatch({ type: "track", attempt: original });
    try {
      let modelRevision = original.modelRevision;
      if (!modelRevision) {
        if (!("draftRevision" in original) || original.draftRevision == null)
          throw new Error("缺少原草稿 revision，请先查询发布记录");
        const intent = await api<PublicationIntent>(
          resource(graph, `publications/${original.publicationId}/prepare`),
          { draftRevision: original.draftRevision },
          "POST",
        );
        modelRevision = intent.modelRevision;
        dispatch({ type: "prepared", intent });
      }
      const status = await api<PublicationResult>(
        resource(graph, `publications/${original.publicationId}`),
      );
      if (status.status !== "COMMITTED") {
        await prepareReview(original.publicationId, modelRevision);
        return;
      }
      await api(
        resource(graph, `publications/${original.publicationId}`),
        { modelRevision },
        "POST",
      );
      const { result, model } = await verifyPublication(original.publicationId);
      if (!model) throw new Error("原提交尚未确认");
      if (
        String(revision) === String(model.draftRevision) &&
        sameJson(value, model.content)
      )
        await syncDraft(result, model, model.draftRevision);
      else
        setMessage(
          `已确认原提交 version ${result.version}，对应模型可读取；当前编辑保留，可从发布历史恢复模型`,
        );
      onSaved();
    } catch (e) {
      dispatch({
        type: "failed",
        fallback: original,
        rejected:
          e instanceof ApiError && (e.status === 400 || e.status === 409),
      });
      setFailure(
        `${(e as Error).message}。保留原标识与本地编辑，请查询原提交结果`,
      );
    } finally {
      setBusy(false);
      dispatch({ type: "refresh" });
    }
  }
  async function restoreModel(source: VersionModel) {
    if (
      !window.confirm(
        `将 version ${source.version} 的映射、说明和布局恢复到编辑器？当前未保存编辑将替换，保存并发布后才会生成新版本。`,
      )
    )
      return;
    setBusy(true);
    setFailure("");
    try {
      const current = await api<Published>(`/graphs/${graph}/schema`);
      const draft = { ...source.content, baseVersion: current.version };
      update(draft);
      setJsonText(pretty(draft));
      setMode("form");
      setSelected(null);
      endRecovery();
      setMessage(
        `已恢复 version ${source.version} 的模型到编辑器 · 基准 version ${current.version} · 尚未保存或发布`,
      );
    } catch (e) {
      setFailure((e as Error).message);
    } finally {
      setBusy(false);
    }
  }

  return {
    attempt,
    review,
    publicationRefresh,
    clearReview,
    endRecovery,
    action,
    checkPublication,
    retryPublication,
    restoreModel,
    confirmReview,
  };
}
