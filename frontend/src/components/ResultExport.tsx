import { useState } from "react";
import { Download } from "lucide-react";
import { resultExport } from "../model/result-export.mjs";
import type { Result, ExecutionSource } from "../model/types";

/** 导出仅下载当前内存结果，来源取自该次成功执行，不读取当前编辑器或重新发查询。 */
export function ResultExport({
  result,
  source,
}: {
  result: Result;
  source: ExecutionSource;
}) {
  const [error, setError] = useState("");
  function save() {
    setError("");
    try {
      const text = resultExport(result, source, new Date().toISOString());
      const url = URL.createObjectURL(
        new Blob([text], { type: "application/json;charset=utf-8" }),
      );
      try {
        const link = document.createElement("a");
        link.href = url;
        link.download =
          `ontograph-${source.graph}-${source.receivedAt}`.replace(
            /[^A-Za-z0-9_-]/g,
            "-",
          ) + ".json";
        link.click();
      } finally {
        window.setTimeout(() => URL.revokeObjectURL(url), 1000);
      }
    } catch (e) {
      setError((e as Error).message);
    }
  }
  return (
    <span className="result-export">
      <button onClick={save}>
        <Download />
        导出当前结果 JSON
      </button>
      {error && (
        <span role="alert" className="error">
          {error}
        </span>
      )}
    </span>
  );
}
