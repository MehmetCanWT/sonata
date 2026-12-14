import { defineConfig } from "vite";
import react from "@vitejs/plugin-react";
import tailwindcss from "@tailwindcss/vite";
import path from "node:path";

const rawBase = process.env.VITE_BASE_PATH;
const base = rawBase ? (rawBase.endsWith("/") ? rawBase : `${rawBase}/`) : "./";

export default defineConfig({
  base,
  plugins: [react(), tailwindcss()],
  resolve: {
    alias: {
      "@": path.resolve(__dirname, "src"),
    },
  },
  build: {
    outDir: "dist",
    emptyOutDir: true,
    rollupOptions: {
      output: {
        manualChunks(id) {
          if (
            id.includes("node_modules/react/") ||
            id.includes("node_modules/react-dom/") ||
            id.includes("node_modules/scheduler/")
          ) {
            return "react-vendor";
          }
          if (id.includes("node_modules/@radix-ui/")) {
            return "radix-vendor";
          }
          if (
            id.includes("node_modules/motion/") ||
            id.includes("node_modules/framer-motion/") ||
            id.includes("node_modules/lenis/")
          ) {
            return "motion-vendor";
          }
        },
      },
    },
  },
});
