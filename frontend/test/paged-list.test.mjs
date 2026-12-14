import test from "node:test";
import assert from "node:assert/strict";
import { createPagedList } from "../src/model/paged-list.mjs";

const deferred = () => {
  let resolve, reject;
  const promise = new Promise((yes, no) => {
    resolve = yes;
    reject = no;
  });
  return { promise, resolve, reject };
};
const page = (ids, nextAfter = null) => ({
  items: ids.map((id) => ({ id })),
  nextAfter,
});
function fixture() {
  const requests = [];
  const list = createPagedList(
    (cursor) => {
      const request = deferred();
      requests.push({ cursor, ...request });
      return request.promise;
    },
    (item) => item.id,
  );
  return { requests, list };
}
const tick = () => Promise.resolve();

test("同游标合并请求，ID去重，消费过的游标不能再次追加", async () => {
  const { list, requests } = fixture();
  const first = list.read();
  await tick();
  requests[0].resolve(page(["a"], "a"));
  await first;
  const next = list.read("a"),
    duplicate = list.read("a");
  assert.equal(next, duplicate);
  assert.equal(list.getSnapshot().loading, true);
  await tick();
  assert.equal(requests.length, 2);
  requests[1].resolve(page(["a", "b"]));
  await next;
  assert.deepEqual(list.getSnapshot().items, page(["a", "b"]).items);
  await list.read("a");
  assert.equal(requests.length, 2);
  assert.equal(list.getSnapshot().loading, false);
});

test("第一页刷新使旧续页失效，迟到失败也不能覆盖新列表", async () => {
  for (const fail of [false, true]) {
    const { list, requests } = fixture();
    const first = list.read();
    await tick();
    requests[0].resolve(page(["a"], "a"));
    await first;
    const next = list.read("a");
    await tick();
    const refresh = list.read();
    await tick();
    requests[2].resolve(page(["new"], "new"));
    await refresh;
    if (fail) requests[1].reject(new Error("old"));
    else requests[1].resolve(page(["old"]));
    assert.equal(await next, null);
    assert.deepEqual(list.getSnapshot().items, page(["new"]).items);
    assert.equal(list.getSnapshot().nextAfter, "new");
  }
});

test("错误后保留游标并允许显式重读，退出与卸载撤销旧响应", async () => {
  const { list, requests } = fixture();
  const failed = list.read();
  await tick();
  requests[0].reject(new Error("unavailable"));
  await assert.rejects(failed, /unavailable/);
  assert.equal(list.getSnapshot().loading, false);
  const retry = list.read();
  await tick();
  requests[1].resolve(page(["a"], "a"));
  await retry;
  const old = list.read("a");
  await tick();
  list.reset();
  requests[2].resolve(page(["old"]));
  await old;
  assert.deepEqual(list.getSnapshot().items, []);
  const unmounted = list.read();
  await tick();
  list.dispose();
  requests[3].resolve(page(["old"]));
  await unmounted;
  assert.deepEqual(list.getSnapshot().items, []);
  assert.equal(await list.read(), null);
  list.activate();
  const mounted = list.read();
  await tick();
  requests[4].resolve(page(["new"]));
  await mounted;
  assert.deepEqual(list.getSnapshot().items, page(["new"]).items);
});
