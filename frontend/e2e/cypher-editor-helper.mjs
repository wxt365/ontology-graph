/** CodeMirror的可访问文本框是contenteditable，直接读取用户可见文本，不能调用inputValue。 */
export async function readCypher(page) {
  return page
    .getByRole("textbox", { name: "Cypher 查询", exact: true })
    .innerText();
}
