import { useEffect, useRef, useState } from "react";
import { SourcePicker } from "./SourcePicker";
import { locationQuery, sourceName } from "../model/source-location.mjs";
import type { SourceLocation } from "../model/types";
import { api } from "../model/client";
import { mappingKeys, validMappingName } from "../model/source-mapping.mjs";
import type { Mapping, SourceColumn, SourceMappingInput } from "../model/types";

export type { SourceColumn, SourceMappingInput } from "../model/types";

/** 目录只读；确认添加前不修改原草稿，收起抽屉仍保留当前选择。 */
export function SourceMappingBuilder({
  kind,
  open,
  disabled,
  vertices,
  onAdd,
  onDirty,
  onDiscard,
}: {
  kind: SourceMappingInput["kind"];
  open: boolean;
  disabled: boolean;
  vertices: Record<string, Mapping>;
  onAdd: (input: SourceMappingInput, columns: SourceColumn[]) => void;
  onDirty: (dirty: boolean) => void;
  onDiscard: () => void;
}) {
  const [location, setLocation] = useState<SourceLocation>({});
  const [cursor, setCursor] = useState<string | null>(null);
  const scope = location.database ? locationQuery(location) : "";
  const ready = !!scope;
  const [step, setStep] = useState(0),
    [prefix, setPrefix] = useState("");
  const [tables, setTables] = useState<{ name: string; type: string }[]>([]);
  const [listing, setListing] = useState(false),
    [listed, setListed] = useState(false);
  const [listError, setListError] = useState("");
  const [table, setTable] = useState(""),
    [columns, setColumns] = useState<SourceColumn[]>([]);
  const [loadedTable, setLoadedTable] = useState("");
  const [loading, setLoading] = useState(false),
    [columnError, setColumnError] = useState("");
  const [retry, setRetry] = useState(0),
    [error, setError] = useState("");
  const [label, setLabel] = useState(""),
    [ids, setIds] = useState<string[]>([]);
  const [properties, setProperties] = useState<
    { name: string; column: string }[]
  >([]);
  const [from, setFrom] = useState(""),
    [to, setTo] = useState("");
  const [src, setSrc] = useState<string[]>([]),
    [dst, setDst] = useState<string[]>([]);
  const listGeneration = useRef(0);
  const edge = kind === "edges";
  useEffect(() => {
    onDirty(!!table);
  }, [table, onDirty]);
  useEffect(
    () => () => {
      listGeneration.current++;
      pending.current?.abort();
    },
    [],
  );
  const pending = useRef<AbortController | null>(null);
  async function browse(search = prefix, after?: string) {
    if (!ready) return;
    pending.current?.abort();
    const controller = new AbortController();
    pending.current = controller;
    const token = ++listGeneration.current;
    setListing(true);
    setListError("");
    if (!after) setTables([]);
    setCursor(null);
    try {
      const values = await api<{ name: string; type: string }[]>(
        `/workbench/api/catalog/tables?limit=100&search=${encodeURIComponent(search)}` +
          (scope ? "&" + scope : "") +
          (after ? "&cursor=" + encodeURIComponent(after) : ""),
        undefined,
        "GET",
        {
          signal: controller.signal,
          onCursor: (next) => {
            if (token === listGeneration.current) setCursor(next);
          },
        },
      );
      if (token === listGeneration.current) {
        setTables((previous) => (after ? [...previous, ...values] : values));
        setListed(true);
      }
    } catch (e) {
      if (token === listGeneration.current) setListError((e as Error).message);
    } finally {
      if (token === listGeneration.current) setListing(false);
    }
  }
  useEffect(() => {
    if (open && !listed && !listing && !listError) void browse("");
  }, [open, scope]);
  useEffect(() => {
    let active = true;
    if (!table || !ready) return;
    const controller = new AbortController();
    setLoading(true);
    setColumnError("");
    setColumns([]);
    setLoadedTable("");
    void api<SourceColumn[]>(
      `/workbench/api/catalog/tables/${encodeURIComponent(table)}/columns` +
        (scope ? "?" + scope : ""),
      undefined,
      "GET",
      { signal: controller.signal },
    )
      .then((values) => {
        if (!active) return;
        if (!values.length)
          throw new Error(
            "没有读到字段，表可能已删除或当前账号不可见，请重选源表",
          );
        setColumns(values);
        setLoadedTable(table);
        // 字段只是可选属性，不将Doris排序键或列名猜成已经验证的图身份。
        setProperties(
          values.filter((column) => validMappingName(column.name)).length <= 128
            ? values
                .filter((column) => validMappingName(column.name))
                .map((column) => ({ name: column.name, column: column.name }))
            : [],
        );
      })
      .catch((e) => {
        if (active) setColumnError(e.message);
      })
      .finally(() => {
        if (active) setLoading(false);
      });
    return () => {
      active = false;
      controller.abort();
    };
  }, [table, retry, scope]);
  function changeLocation(next: SourceLocation) {
    if (
      table &&
      !window.confirm("更换来源会清空本次向导的源表、键列和属性，继续？")
    )
      return false;
    listGeneration.current++;
    pending.current?.abort();
    setLocation(next);
    setTables([]);
    setPrefix("");
    setListed(false);
    setListing(false);
    setListError("");
    setColumnError("");
    setCursor(null);
    resetTable("");
    return true;
  }
  function selectTable(name: string) {
    if (name === table) return;
    if (step > 0) return;
    if (table && !window.confirm("更换源表会重置本次向导的字段配置，继续？"))
      return;
    resetTable(name);
  }
  function resetTable(name: string) {
    setTable(name);
    setColumns([]);
    setLoadedTable("");
    setLoading(!!name);
    setLabel(validMappingName(name) ? name : "");
    setIds([]);
    setFrom("");
    setTo("");
    setSrc([]);
    setDst([]);
    setProperties([]);
    setError("");
  }
  const input: SourceMappingInput = {
    ...location,
    kind,
    table,
    label,
    idColumns: ids,
    properties,
    from,
    to,
    srcColumns: src,
    dstColumns: dst,
  };
  function validate() {
    if (
      !table ||
      loadedTable !== table ||
      loading ||
      columnError ||
      !columns.length
    )
      return "请先读取所选源表的字段";
    if (!validMappingName(label))
      return "请填写合法标签：字母或下划线开头，最长128字符";
    const available = new Set(columns.map((column) => column.name));
    if (
      !ids.length ||
      ids.length > 8 ||
      new Set(ids).size !== ids.length ||
      ids.some((id) => !available.has(id))
    )
      return "请选择1～8个不重复的身份键列";
    if (
      properties.length > 128 ||
      new Set(properties.map((p) => p.name)).size !== properties.length ||
      properties.some((p) => !validMappingName(p.name))
    )
      return "属性最多128个，技术名称须合法且不重复";
    if (
      edge &&
      (!from ||
        !to ||
        !Object.hasOwn(vertices, from) ||
        !Object.hasOwn(vertices, to) ||
        src.length !== mappingKeys(vertices[from]).length ||
        dst.length !== mappingKeys(vertices[to]).length ||
        !src.length ||
        !dst.length ||
        src.some((key) => !available.has(key)) ||
        dst.some((key) => !available.has(key)) ||
        new Set(src).size !== src.length ||
        new Set(dst).size !== dst.length)
    )
      return "请按顶点身份键的顺序配置源、目标端点列";
    return "";
  }
  function columnSelect(
    title: string,
    value: string,
    change: (value: string) => void,
  ) {
    return (
      <select
        aria-label={title}
        value={value}
        onChange={(event) => {
          change(event.target.value);
          setError("");
        }}
      >
        <option value="">选择源列</option>
        {columns.map((column) => (
          <option key={column.name} value={column.name}>
            {column.name} · {column.type}
          </option>
        ))}
      </select>
    );
  }
  function endpoint(source: boolean) {
    const name = source ? "源" : "目标",
      selected = source ? from : to,
      selectedKeys = source ? src : dst;
    return (
      <section className="source-endpoint">
        <label>
          {name}顶点
          <select
            aria-label={`映射${name}顶点`}
            value={selected}
            onChange={(event) => {
              const value = event.target.value;
              if (source) {
                setFrom(value);
                setSrc(mappingKeys(vertices[value]).map(() => ""));
              } else {
                setTo(value);
                setDst(mappingKeys(vertices[value]).map(() => ""));
              }
              setError("");
            }}
          >
            <option value="">选择顶点</option>
            {Object.entries(vertices)
              .filter(
                ([, mapping]) => mapping.table && mappingKeys(mapping).length,
              )
              .map(([label, vertex]) => (
                <option key={label} value={label}>
                  {label}
                  {vertex.database ? " · " + sourceName(vertex) : ""}
                </option>
              ))}
          </select>
        </label>
        {selected &&
          Object.hasOwn(vertices, selected) &&
          mappingKeys(vertices[selected]).map((key, index) => (
            <label key={`${selected}/${index}`}>
              {name}列 → {selected}.{key}
              {columnSelect(
                `${name}端点第${index + 1}列`,
                selectedKeys[index] ?? "",
                (value) => {
                  const next = [...selectedKeys];
                  next[index] = value;
                  (source ? setSrc : setDst)(next);
                },
              )}
            </label>
          ))}
      </section>
    );
  }
  return (
    <div className="source-builder" aria-label="从Doris表建图">
      <ol className="mapping-steps" aria-label="添加映射步骤">
        {["选择源表", "配置映射", "确认添加"].map((title, index) => (
          <li key={title} aria-current={step === index ? "step" : undefined}>
            {index + 1} · {title}
          </li>
        ))}
      </ol>
      <p className="subtle">
        读取服务已配置的 Doris
        数据库。添加只修改本地草稿，检查发布后才用于查询。
      </p>
      <fieldset disabled={disabled}>
        {step === 0 ? (
          <>
            <SourcePicker
              initial
              value={location}
              resetCatalog={(catalog) =>
                changeLocation(catalog ? { catalog } : {})
              }
              onChange={changeLocation}
            />
            <form
              onSubmit={(event) => {
                event.preventDefault();
                void browse();
              }}
            >
              <label>
                表名前缀
                <div className="inline">
                  <input
                    aria-label="源表名前缀"
                    maxLength={256}
                    value={prefix}
                    disabled={!ready}
                    onChange={(event) => {
                      setPrefix(event.target.value);
                      setCursor(null);
                    }}
                    placeholder="留空浏览表和视图"
                  />
                  <button disabled={!ready || listing} type="submit">
                    {listing ? "读取中" : "查找源表"}
                  </button>
                </div>
              </label>
            </form>
            {listError && (
              <p role="alert" className="error">
                目录读取失败：{listError}{" "}
                <button onClick={() => void browse()}>重试目录读取</button>
              </p>
            )}
            <div
              className="source-table-list"
              role="group"
              aria-label="Doris源表和视图"
              aria-busy={listing}
            >
              {tables.map((item) => (
                <button
                  key={item.name}
                  className={table === item.name ? "selected" : ""}
                  aria-pressed={table === item.name}
                  onClick={() => selectTable(item.name)}
                >
                  <span>{item.name}</span>
                  <span className="subtle">
                    {item.type === "VIEW" ? "视图" : "表"}
                  </span>
                </button>
              ))}
            </div>
            {listed && !listing && !listError && !tables.length && (
              <p role="status">
                没有匹配的表或视图，请调整前缀或检查当前 Doris 账号权限。
              </p>
            )}
            {cursor && (
              <button
                type="button"
                disabled={listing}
                onClick={() => void browse(prefix, cursor)}
              >
                加载更多表
              </button>
            )}
            {table && (
              <p role="status">
                已选择 {sourceName(input)} ·{" "}
                {loading ? "正在读取字段" : `${columns.length} 个字段`}
              </p>
            )}
            {columnError && (
              <p role="alert" className="error">
                {columnError}{" "}
                <button onClick={() => setRetry((value) => value + 1)}>
                  重试字段读取
                </button>
              </p>
            )}
          </>
        ) : step === 1 ? (
          <>
            <p className="source-selection">
              来源 <code>{sourceName(input)}</code> · {edge ? "边" : "顶点"}
            </p>
            <label>
              {edge ? "边标签" : "顶点标签"}
              <input
                aria-label="映射标签"
                value={label}
                maxLength={128}
                onChange={(event) => {
                  setLabel(event.target.value);
                  setError("");
                }}
              />
            </label>
            <h3>选择身份键</h3>
            <p className="subtle">
              每条{edge ? "边" : "顶点"}
              需要稳定且唯一的身份；不自动生成，也不默认使用排序键。数据唯一性可在“检查与预览”中检查。
            </p>
            {ids.map((id, index) => (
              <div className="inline" key={index}>
                <label>
                  身份键 {index + 1}
                  {columnSelect(`身份键第${index + 1}列`, id, (value) =>
                    setIds(ids.map((key, i) => (i === index ? value : key))),
                  )}
                </label>
                <button
                  aria-label={`移除身份键第${index + 1}列`}
                  onClick={() => setIds(ids.filter((_, i) => i !== index))}
                >
                  移除
                </button>
              </div>
            ))}
            <button
              disabled={ids.length >= 8}
              onClick={() => setIds([...ids, ""])}
            >
              添加身份键列
            </button>
            {edge && (
              <>
                <h3>连接起点和终点</h3>
                <p className="subtle">
                  按顶点身份键顺序逐列绑定；类型兼容性在服务端检查时验证。
                </p>
                {endpoint(true)}
                {endpoint(false)}
              </>
            )}
            <h3>选择属性 · {properties.length}/128</h3>
            <p className="subtle">
              实际类型来自
              Doris。字段名不符合技术名称规则时，可勾选后填写属性别名；超过128个可用字段时需手动选择。
            </p>
            <div className="source-properties">
              {columns.map((column) => {
                const property = properties.find(
                  (value) => value.column === column.name,
                );
                return (
                  <div className="source-property" key={column.name}>
                    <label className="check">
                      <input
                        type="checkbox"
                        aria-label={`映射属性 ${column.name}`}
                        checked={!!property}
                        disabled={!property && properties.length >= 128}
                        onChange={(event) =>
                          setProperties(
                            event.target.checked
                              ? [
                                  ...properties,
                                  {
                                    column: column.name,
                                    name: validMappingName(column.name)
                                      ? column.name
                                      : "",
                                  },
                                ]
                              : properties.filter(
                                  (item) => item.column !== column.name,
                                ),
                          )
                        }
                      />
                      {column.name}
                    </label>
                    <span className="subtle">
                      {column.type}
                      {column.nullable ? " · 可空" : ""}
                    </span>
                    {property && (
                      <input
                        aria-label={`属性别名 ${column.name}`}
                        maxLength={128}
                        value={property.name}
                        onChange={(event) =>
                          setProperties(
                            properties.map((item) =>
                              item.column === column.name
                                ? { ...item, name: event.target.value }
                                : item,
                            ),
                          )
                        }
                      />
                    )}
                  </div>
                );
              })}
            </div>
          </>
        ) : (
          <>
            <h3>
              {label} · {edge ? "边" : "顶点"}
            </h3>
            <dl className="mapping-summary">
              <dt>Doris 来源</dt>
              <dd>{sourceName(input)}</dd>
              <dt>身份键（有序）</dt>
              <dd>{ids.join(" → ")}</dd>
              {edge && (
                <>
                  <dt>源端点</dt>
                  <dd>
                    {from} · {src.join(", ")}
                  </dd>
                  <dt>目标端点</dt>
                  <dd>
                    {to} · {dst.join(", ")}
                  </dd>
                </>
              )}
              <dt>属性</dt>
              <dd>{properties.length} 个</dd>
            </dl>
            <p>
              添加后可以继续添加顶点或边，再从“检查与预览”查看样例，最后校验并发布。此处不会创建或修改
              Doris 表。
            </p>
          </>
        )}
        {error && (
          <p role="alert" className="error">
            {error}
          </p>
        )}
        <div className="actions source-builder-actions">
          <button
            onClick={() => {
              if (
                !table ||
                window.confirm("放弃本次尚未添加的映射配置？原草稿不受影响。")
              )
                onDiscard();
            }}
          >
            放弃本次配置
          </button>
          {step > 0 && (
            <button
              onClick={() => {
                setStep(step - 1);
                setError("");
              }}
            >
              上一步
            </button>
          )}
          {step < 2 ? (
            <button
              className="primary"
              disabled={
                step === 0 &&
                (!table ||
                  loadedTable !== table ||
                  loading ||
                  !!columnError ||
                  !columns.length)
              }
              onClick={() => {
                const problem = step === 1 ? validate() : "";
                setError(problem);
                if (!problem) setStep(step + 1);
              }}
            >
              {step === 0 ? "配置映射" : "检查本次配置"}
            </button>
          ) : (
            <button
              className="primary"
              onClick={() => {
                try {
                  const problem = validate();
                  if (problem) throw new Error(problem);
                  onAdd(input, columns);
                } catch (e) {
                  setError((e as Error).message);
                }
              }}
            >
              添加到草稿
            </button>
          )}
        </div>
      </fieldset>
    </div>
  );
}
