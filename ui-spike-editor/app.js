import { initialize } from "./catalog.js";
import { setupAdmin } from "./admin.js";
import { setupHost, historyPage, leaveHistory } from "./host.js";
import { startEditor } from "./editor.js";
const root = document.getElementById("mb"),
  $ = (id) => document.getElementById(id);

let custom;
try {
  await initialize();
} catch (e) {
  $("materials").disabled = $("manage").disabled = true;
  document.querySelector(".demo-banner").textContent =
    "目录读取失败。请检查空间后重启，本次仅开放文字与历史。";
}
const editor = startEditor(
  () => $("activeAccount").value,
  (data) => custom(data),
);
custom = setupAdmin(editor);
setupHost(editor);
function navigate(page) {
  root.querySelectorAll(".page").forEach((p) => (p.hidden = p.id !== page));
  root.querySelectorAll(".nav").forEach((n) => {
    const active = n.dataset.page === page;
    n.classList.toggle("active", active);
    if (active) n.setAttribute("aria-current", "page");
    else n.removeAttribute("aria-current");
  });
  root.querySelector(".content").scrollTop = 0;
  if (page === "edit") editor.fit();
  if (page === "history") historyPage();
  else leaveHistory();
}
root
  .querySelectorAll("[data-page]")
  .forEach((n) => (n.onclick = () => navigate(n.dataset.page)));
root.querySelectorAll("[data-go]").forEach(
  (n) =>
    (n.onclick = () => {
      navigate(n.dataset.go);
    }),
);
navigate("edit");
