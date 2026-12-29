import type { Mapping, Appearance } from "../model/types";

export function AppearanceEditor({
  value,
  edge,
  onChange,
  mapping,
}: {
  value: Appearance;
  edge: boolean;
  onChange: (v: Appearance) => void;
  mapping: Mapping;
}) {
  return (
    <>
      <details className="mapping-secondary">
        <summary>显示名称与说明</summary>
        <label>
          显示名称
          <input
            value={value.displayName ?? ""}
            onChange={(e) =>
              onChange({ ...value, displayName: e.target.value })
            }
          />
        </label>
        <label>
          说明
          <textarea
            value={value.description ?? ""}
            onChange={(e) =>
              onChange({ ...value, description: e.target.value })
            }
          />
        </label>
        <label>
          颜色
          <input
            type="color"
            value={value.color ?? "#126e65"}
            onChange={(e) => onChange({ ...value, color: e.target.value })}
          />
        </label>
        <label>
          画布显示属性
          <select
            aria-label="画布显示属性"
            value={value.displayProperty ?? ""}
            onChange={(e) =>
              onChange({
                ...value,
                displayProperty: e.target.value || undefined,
              })
            }
          >
            <option value="">自动（优先 name）</option>
            {Object.keys(mapping.properties).map((name) => (
              <option key={name} value={name}>
                {name === "name" ? `${name}（推荐）` : name}
              </option>
            ))}
          </select>
          <span className="subtle">
            查询实例图优先显示该属性。留空时自动使用 name，找不到可用值再回退到标签和身份。
          </span>
        </label>
        {edge && (
          <label>
            关系基数（说明）
            <select
              value={value.cardinality ?? ""}
              onChange={(e) =>
                onChange({ ...value, cardinality: e.target.value || undefined })
              }
            >
              <option value="">未声明</option>
              {["one-to-one", "one-to-many", "many-to-one", "many-to-many"].map(
                (v) => (
                  <option key={v}>{v}</option>
                ),
              )}
            </select>
          </label>
        )}
      </details>
      <details className="mapping-secondary">
        <summary>属性期望类型</summary>
        {Object.keys(mapping.properties).map((name) => (
          <label key={name}>
            {name} 期望类型
            <select
              value={value.properties?.[name]?.type ?? "unknown"}
              onChange={(e) =>
                onChange({
                  ...value,
                  properties: {
                    ...value.properties,
                    [name]: {
                      ...value.properties?.[name],
                      type: e.target.value,
                    },
                  },
                })
              }
            >
              {[
                "unknown",
                "string",
                "integer",
                "decimal",
                "double",
                "boolean",
                "date",
                "datetime",
                "enum",
              ].map((v) => (
                <option key={v}>{v}</option>
              ))}
            </select>
          </label>
        ))}
        <p className="subtle">
          期望类型不转换源数据，与 Doris
          类型不兼容时发布会拒绝。基数和枚举值范围仅作说明
        </p>
      </details>
    </>
  );
}
