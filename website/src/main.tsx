import { StrictMode } from "react";
import { createRoot } from "react-dom/client";
import "lenis/dist/lenis.css";
import App from "./App";
import "./styles/globals.css";

const root = document.getElementById("root");
if (!root) throw new Error("Website root element is missing");

createRoot(root).render(
  <StrictMode>
    <App />
  </StrictMode>,
);
