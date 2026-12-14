/** 普通列表的请求状态；不复用查询执行状态机，也不自动重试。
 * @template T
 * @param {(cursor?: string) => Promise<{items: T[], nextAfter: string|null}>} fetchPage
 * @param {(item:T) => string} identity
 */
export function createPagedList(fetchPage, identity) {
  /** @type {{items:T[], nextAfter:string|null, loading:boolean}} */
  let snapshot = { items: [], nextAfter: null, loading: false };
  let generation = 0,
    active = true;
  /** @type {Map<string, Promise<{items:T[],nextAfter:string|null}|null>>} */
  const pending = new Map();
  /** @type {Set<() => void>} */
  const listeners = new Set();
  const publish = () => listeners.forEach((listener) => listener());
  /** 刷新或退出使旧响应失效；过期请求的错误也不能覆盖新列表。 */
  function reset() {
    generation++;
    pending.clear();
    snapshot = { items: [], nextAfter: null, loading: false };
    publish();
  }
  /** @param {string} [cursor] */
  function read(cursor) {
    if (!active) return Promise.resolve(null);
    const key = cursor ?? "";
    const existing = pending.get(key);
    if (existing) return existing;
    // 续页只接受当前服务端游标。刷新会撤销所有旧续页，不能重复追加已经消费的游标。
    if (cursor && cursor !== snapshot.nextAfter) return Promise.resolve(null);
    if (!cursor) {
      generation++;
      pending.clear();
    }
    const token = generation;
    snapshot = { ...snapshot, loading: true };
    const request = Promise.resolve()
      .then(() => fetchPage(cursor))
      .then((page) => {
        if (!active || token !== generation) return null;
        const merged = new Map(
          (cursor ? snapshot.items : []).map((item) => [identity(item), item]),
        );
        page.items.forEach((item) => merged.set(identity(item), item));
        snapshot = {
          ...snapshot,
          items: [...merged.values()],
          nextAfter: page.nextAfter,
        };
        return page;
      })
      .catch((error) => {
        if (!active || token !== generation) return null;
        throw error;
      })
      .finally(() => {
        if (!active || token !== generation) return;
        pending.delete(key);
        snapshot = { ...snapshot, loading: pending.size > 0 };
        publish();
      });
    pending.set(key, request);
    publish();
    return request;
  }
  return {
    read,
    reset,
    getSnapshot: () => snapshot,
    /** @param {() => void} listener */
    subscribe(listener) {
      listeners.add(listener);
      return () => {
        listeners.delete(listener);
      };
    },
    activate() {
      active = true;
    },
    dispose() {
      active = false;
      reset();
    },
  };
}
