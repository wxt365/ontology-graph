import { useEffect, useRef, useState } from "react";
import { api } from "../model/client";
import type { SourceLocation } from "../model/types";

type Page = { items: { name: string }[]; nextCursor: string | null };
type Option = Required<SourceLocation>;

/** 所有页都按当前权限获取。刷新失败时丢弃旧目录，不用缓存替用户选择来源。 */
async function names(path: string, signal: AbortSignal) {
  const names: string[] = [];
  let cursor: string | null = null;
  do {
    const suffix: string = cursor
      ? "&cursor=" + encodeURIComponent(cursor)
      : "";
    const page: Page = await api(path + suffix, undefined, "GET", { signal });
    names.push(...page.items.map((item) => item.name));
    if (page.nextCursor && page.nextCursor === cursor)
      throw new Error("目录游标没有前进，请重新刷新");
    cursor = page.nextCursor;
  } while (cursor);
  return names;
}

export function SourcePicker({
  value,
  onChange,
  initial = false,
  resetCatalog,
}: {
  value: SourceLocation;
  onChange: (location: Option) => void;
  initial?: boolean;
  resetCatalog?: (catalog: string) => boolean;
}) {
  const [catalogs, setCatalogs] = useState<string[]>([]);
  const [catalog, setCatalog] = useState(value.catalog ?? "");
  const [databases, setDatabases] = useState<string[]>([]);
  const [revision, setRevision] = useState(0);
  const [error, setError] = useState("");
  const [loading, setLoading] = useState(true);
  const selected = useRef(value);
  selected.current = value;
  const change = useRef(onChange);
  change.current = onChange;

  useEffect(() => {
    const request = new AbortController();
    setError("");
    setLoading(true);
    setCatalogs([]);
    setDatabases([]);
    void names("/workbench/api/catalog/catalogs?limit=100", request.signal)
      .then((items) => {
        if (request.signal.aborted) return;
        setCatalogs(items);
        setCatalog(
          selected.current.catalog ?? (items.length === 1 ? items[0] : ""),
        );
        setLoading(false);
      })
      .catch((e) => {
        if (!request.signal.aborted) {
          setLoading(false);
          setError(e.message);
        }
      });
    return () => request.abort();
  }, [revision]);

  useEffect(() => {
    setCatalog(value.catalog ?? (catalogs.length === 1 ? catalogs[0] : ""));
  }, [catalogs, value.catalog]);

  useEffect(() => {
    setDatabases([]);
    if (!catalog || !catalogs.includes(catalog)) return;
    const request = new AbortController();
    setLoading(true);
    setError("");
    void names(
      "/workbench/api/catalog/databases?limit=100&catalog=" +
        encodeURIComponent(catalog),
      request.signal,
    )
      .then((items) => {
        if (request.signal.aborted) return;
        setDatabases(items);
        setLoading(false);
        if (!selected.current.database && items.length === 1)
          change.current({ catalog, database: items[0] });
      })
      .catch((e) => {
        if (!request.signal.aborted) {
          setLoading(false);
          setError(e.message);
        }
      });
    return () => request.abort();
  }, [catalog, catalogs, initial]);

  const current = value.catalog === catalog ? value.database : undefined;
  return (
    <div className="source-picker">
      {(catalogs.length > 1 || (catalog && !catalogs.includes(catalog))) && (
        <label>
          Catalog
          <select
            aria-label="来源 Catalog"
            value={catalog}
            onChange={(event) => {
              if (resetCatalog && !resetCatalog(event.target.value)) return;
              setDatabases([]);
              setCatalog(event.target.value);
            }}
          >
            <option value="" disabled>
              选择 Catalog
            </option>
            {catalog && !catalogs.includes(catalog) && (
              <option value={catalog}>{catalog}（不可用）</option>
            )}
            {catalogs.map((item) => (
              <option key={item}>{item}</option>
            ))}
          </select>
        </label>
      )}
      <label>
        数据库
        <select
          aria-label="来源数据库"
          disabled={loading || !catalog || !!error}
          value={current ?? ""}
          onChange={(event) => {
            if (event.target.value)
              change.current({ catalog, database: event.target.value });
          }}
        >
          <option value="" disabled>
            选择数据库
          </option>
          {current && !databases.includes(current) && (
            <option value={current}>
              {current}
              {loading ? "" : "（不可用）"}
            </option>
          )}
          {databases.map((item) => (
            <option key={item}>{item}</option>
          ))}
        </select>
      </label>
      <button
        type="button"
        onClick={() => {
          if (resetCatalog && !resetCatalog(catalog)) return;
          setRevision((v) => v + 1);
        }}
      >
        刷新目录
      </button>
      {!initial && value.catalog && catalog !== value.catalog && (
        <p role="status">
          选定数据库并确认后才会切换，当前绑定仍为 {value.catalog}.
          {value.database}
        </p>
      )}
      {error && (
        <p role="alert" className="error">
          {error}
        </p>
      )}
      {!loading && !error && !catalogs.length && <p>暂无可读的数据库</p>}
    </div>
  );
}
