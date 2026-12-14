import { defineConfig, loadEnv } from "vite";
import { requestLimits } from "./src/model/request-limits.mjs";
export default defineConfig(({ mode }) => {
  // 构建和开发启动时先校验，避免非法配置生成一个打开后才报错的工作台。
  requestLimits(loadEnv(mode, process.cwd(), "VITE_"));
  return {
    base: "/workbench/",
    build: { chunkSizeWarningLimit: 1000 },
    server: {
      proxy: {
        "/graphs": "http://127.0.0.1:8080",
        "/workbench/api": "http://127.0.0.1:8080",
      },
    },
  };
});
