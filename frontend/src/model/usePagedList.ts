import { useEffect, useMemo, useSyncExternalStore } from "react";
import { createPagedList } from "./paged-list.mjs";

/** scope变化或卸载时撤销旧列表；列表loading独立于保存、发布和查询的busy。 */
export function usePagedList<T>(
  scope: string,
  fetchPage: (
    cursor?: string,
  ) => Promise<{ items: T[]; nextAfter: string | null }>,
  identity: (item: T) => string,
) {
  const controller = useMemo(
    () => createPagedList(fetchPage, identity),
    [scope],
  );
  const state = useSyncExternalStore(
    controller.subscribe,
    controller.getSnapshot,
  );
  useEffect(() => {
    controller.activate();
    return () => controller.dispose();
  }, [controller]);
  return { ...state, list: controller.read, reset: controller.reset };
}
