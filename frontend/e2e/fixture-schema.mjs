import { readFileSync } from "node:fs";

// 浏览器回归只绑定本轮创建的独立库，保留示例中每个元素的表名。
export const location = {
  catalog: "internal",
  database: process.env.WORKBENCH_E2E_DATABASE || "graph_demo",
};

export function fixtureSchema(file = "modern/schema.json") {
  const schema = JSON.parse(
    readFileSync(new URL("../../examples/" + file, import.meta.url), "utf8"),
  );
  for (const group of [schema.vertices, schema.edges]) {
    for (const mapping of Object.values(group)) {
      if (mapping.catalog !== "internal" || mapping.database !== "graph_demo")
        throw new Error("仅允许替换单库示例的测试库名");
      mapping.database = location.database;
    }
  }
  return schema;
}
