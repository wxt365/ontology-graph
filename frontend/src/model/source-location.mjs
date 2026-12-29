/** 仅未选表的草稿可以暂时没有位置。
 * @param {{catalog?: unknown, database?: unknown, table?: unknown}} value
 * @returns {{catalog?: string, database?: string}} */
export function locationOf(value) {
  const { catalog, database } = value;
  if (!value.table && !Object.hasOwn(value, "catalog") && !Object.hasOwn(value, "database"))
    return {};
  const name = /^[A-Za-z_][A-Za-z_0-9]*$/;
  if (
    typeof catalog !== "string" ||
    !name.test(catalog) ||
    typeof database !== "string" ||
    !name.test(database)
  )
    throw new Error("Catalog 和数据库必须同时填写，且均为合法标识符");
  return { catalog, database };
}

/** @param {{catalog?: string, database?: string}} value */
export function locationQuery(value) {
  const location = locationOf(value);
  return location.catalog ? new URLSearchParams(location).toString() : "";
}

/** @param {{catalog?: string, database?: string, table?: string | null}} value */
export function sourceName(value) {
  return [value.catalog, value.database, value.table].filter(Boolean).join(".");
}
