import type { LogicalProperty } from "../model/types";

export function PropertyForm({
  id,
  value: p,
  columns,
  onChange,
  onRemove,
}: {
  id: string;
  value: LogicalProperty;
  columns: { name: string; type: string }[];
  onChange: (value: LogicalProperty) => void;
  onRemove: () => void;
}) {
  return (
    <section className="logical-property" aria-label={`逻辑属性 ${id}`}>
      <p className="subtle">属性稳定标识 {id}</p>
      <label>
        属性技术名称
        <input
          aria-label={`逻辑属性 ${id} 技术名称`}
          value={p.name ?? ""}
          onChange={(event) => onChange({ ...p, name: event.target.value })}
        />
      </label>
      <label>
        属性显示名称
        <input
          aria-label={`逻辑属性 ${id} 显示名称`}
          value={p.displayName ?? ""}
          onChange={(event) =>
            onChange({ ...p, displayName: event.target.value })
          }
        />
      </label>
      <label>
        源列
        <input
          aria-label={`逻辑属性 ${id} 源列`}
          value={p.column ?? ""}
          onChange={(event) => onChange({ ...p, column: event.target.value })}
        />
      </label>
      <p className="subtle">
        实际类型：
        {columns.find((column) => column.name === p.column)?.type ??
          "未绑定或尚未读取"}
      </p>
      <label>
        期望类型
        <select
          aria-label={`逻辑属性 ${id} 期望类型`}
          value={p.type ?? "unknown"}
          onChange={(event) =>
            onChange({
              ...p,
              type: event.target.value,
              enumValues:
                event.target.value === "enum" ? (p.enumValues ?? []) : null,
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
          ].map((type) => (
            <option key={type}>{type}</option>
          ))}
        </select>
      </label>
      <label>
        属性说明
        <textarea
          aria-label={`逻辑属性 ${id} 说明`}
          value={p.description ?? ""}
          onChange={(event) =>
            onChange({ ...p, description: event.target.value })
          }
        />
      </label>
      <label>
        单位
        <input
          aria-label={`逻辑属性 ${id} 单位`}
          value={p.unit ?? ""}
          onChange={(event) => onChange({ ...p, unit: event.target.value })}
        />
      </label>
      {p.type === "enum" && (
        <>
          <label>
            枚举成员（每行一个）
            <textarea
              aria-label={`逻辑属性 ${id} 枚举成员`}
              value={(p.enumValues ?? []).join("\n")}
              onChange={(event) =>
                onChange({
                  ...p,
                  enumValues:
                    event.target.value === ""
                      ? []
                      : event.target.value.split("\n"),
                })
              }
            />
          </label>
          <p className="subtle">
            枚举是模型声明，查询按真实数据返回；不据此过滤源数据或声称已验证全部取值。
          </p>
        </>
      )}
      <button onClick={onRemove}>移除此逻辑属性</button>
    </section>
  );
}
