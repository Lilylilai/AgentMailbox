import { deviceProof, plate, renderIncoming, comparison } from "./raster.js";
import { expand, image, unpack64 } from "./catalog.js";
const $ = (id) => document.getElementById(id);
const labels = {
  permission_required: "需要蓝牙权限",
  bluetooth_off: "蓝牙已关闭",
  unpaired: "尚未配对",
  disconnected: "未连接",
  connecting: "正在连接",
  probing: "正在探测",
  ready: "已就绪",
  disconnecting: "正在断开",
  error: "连接失败",
};
const states = {
  WAITING_FOR_PRINTER: "打印机断开",
  READY_TO_PRINT: "待人工发送",
  RECEIVED: "服务已入队",
  DEVICE_ACCEPTED: "设备已接收 · 出纸完成未验证",
  UNCERTAIN: "结果待确认",
  FAILED: "发送失败",
  PRINT_CONFIRMED: "旧版人工确认",
  EXPIRED: "任务已过期",
  SENDING: "发送中",
  CANCELLED: "已取消",
  AWAITING_CONFIRMATION: "待确认",
};
let port,
  editor,
  offset = 0;
function error(s) {
  $(
    $("viewer").open
      ? "viewError"
      : !$("history").hidden
        ? "historyMessage"
        : !$("connect").hidden
          ? "reason"
          : "message",
  ).textContent = s;
}
function send(action, params = {}) {
  if (!port) return error("请在安卓本机应用中操作。");
  port.postMessage(JSON.stringify({ action, ...params }));
}
function status(msg) {
  const ready = msg.bluetooth === "ready";
  $("printerState").textContent = labels[msg.bluetooth] || "状态未知";
  $("printerState").classList.toggle("offline", !ready);
  $("printerSwitch").disabled = [
    "connecting",
    "probing",
    "disconnecting",
  ].includes(msg.bluetooth);
  $("printerSwitch").textContent = ready
    ? "断开"
    : msg.bluetooth === "permission_required"
      ? "授权"
      : "连接";
  $("printerSwitch").onclick = () => send(ready ? "disconnect" : "connect");
  $("reason").textContent = msg.reason;
  $("pendingHint").textContent = msg.pending
    ? msg.pending + " 张待处理"
    : "暂无等待中的任务";
}
function endpoint(msg) {
  const labels = {
    stopped:"已停止", starting:"正在启动", listening:"运行中", stopping:"正在停止",
    port_conflict:"端口占用", permission_error:"请检查权限", crashed:"上次意外中断", error:"服务错误"
  };
  $("directState").textContent = !Number.isInteger(msg.direct) ? "等待本机状态" :
    msg.direct ? msg.direct+" 个账户已授权" : "已关闭";
  $("directStop").disabled = !msg.direct;
  $("directAdmin").disabled = false;
  const live = msg.local === "listening";
  const busy = ["starting","stopping"].includes(msg.local);
  $("localState").textContent = labels[msg.local] || "状态未知";
  $("localState").classList.toggle("offline", !live);
  $("localControl").disabled = busy || !labels[msg.local];
  $("localControl").textContent = live ? "停止" : "启动";
  $("localControl").onclick = () => send(live ? "localStop" : "localStart");
  $("localPort").disabled = busy || live;
  $("localPort").textContent = "端口 " + msg.port;
  const root = "http://127.0.0.1:" + msg.port;
  $("mcpAddress").textContent = root + "/mcp";
  $("restAddress").textContent = root + "/api/v1";
  $("requestTime").textContent = "最近请求 · " + (msg.last ? new Date(msg.last).toLocaleString() : "暂无");
  $("localError").textContent = msg.error || "";
  const remoteStates = {
    not_configured:"未配置",unavailable:"不可用",stopped:"已停止",starting:"正在启动",
    registered:"已接入边缘 · 等待验证",online:"在线",degraded:"连接不稳",auth_error:"凭据错误",
    route_error:"路由错误",network_down:"网络不可用",exited:"意外退出",permission_error:"通知权限受限",
    port_conflict:"回源端口占用",stopping:"正在停止"
  };
  const named=msg.mode==="named", running=msg.running===true;
  const verified=running && msg.oauth && msg.exposure==="online" && msg.base?.startsWith("https://");
  const tips={
    registered:"等待公网域名与本机回源验证", degraded:"公网探测失败，正在复查",
    route_error:"请检查固定域名和回源端口 18766",auth_error:"请停止后重新配置 Tunnel Token",
    network_down:"请检查网络连接",permission_error:"请允许前台通知",
    exited:running?"进程退出，正在退避重连":"进程已退出，需手动启动",
    port_conflict:"请释放 127.0.0.1 的 18766 端口"
  };
  $("tunnelState").textContent=verified?"在线":msg.exposure==="online"?"等待验证":remoteStates[msg.exposure]||"等待本机状态";
  $("tunnelState").classList.toggle("offline",!verified);
  $("edgeMode").textContent=named?"Named · 固定域名":"Quick · 临时地址";
  $("oauthState").textContent=msg.oauth?"OAuth · 已启用":"OAuth · 未运行";
  $("tunnelDetail").textContent=tips[msg.exposure] || msg.detail ||
    (named?"ChatGPT OAuth · 独立回源 18766":(msg.changed?"地址已变更 · ":"")+"临时验收最多 15 分钟，重连会更换地址");
  const stage=msg.oauthDiagnostic;
  const known=["CONTINUE_ORIGIN_MISMATCH","CONTINUE_TICKET_EXPIRED","CONTINUE_TICKET_INVALID",
    "TOKEN_INVALID_REQUEST","TOKEN_INVALID_GRANT"];
  const diagnostic=$("oauthDiagnostic");
  diagnostic.hidden=!(running && msg.oauth && known.includes(stage));
  diagnostic.textContent=diagnostic.hidden?"":"最近一次 OAuth 错误 · "+stage;
  $("remoteURL").textContent=msg.base || "";
  $("remoteURL").hidden=!msg.base;
  $("edgeTime").textContent="最近连接 · "+(msg.edgeLast?new Date(msg.edgeLast).toLocaleString():"暂无");
  $("tunnelSwitch").disabled=running;
  $("cloudToggle").disabled=!msg.mode || msg.exposure==="stopping";
  $("cloudToggle").textContent=running?"停止":"启动";
  $("cloudToggle").onclick=()=>send(running?"cloudStop":"cloudStart");
  $("cloudRetry").hidden=!running;
  $("cloudCopy").hidden=!verified;
  $("oauthAdmin").disabled=!msg.oauth;
  const bearer=named && msg.bearerOn===true;
  const address=named && running ? msg.bearerURL || "" : "";
  $("bearerPanel").hidden=!named;
  $("bearerURL").hidden=!address;
  $("bearerURL").textContent=address;
  $("bearerState").textContent="公网 Bearer · "+(bearer?"已开启":"已关闭");
  $("bearerCopy").disabled=!address;
  $("bearerAccounts").disabled=!named;
  $("bearerToggle").disabled=!bearer && !(verified && address);
  $("bearerToggle").textContent=bearer?"关闭":"开启";
  $("bearerToggle").onclick=()=>send(bearer?"bearerOff":"bearerOn");
  for(const id of ["localAccounts","localCopy","accountAdmin"]) $(id).disabled=false;
}
function accounts(items) {
  const select = $("activeAccount"), prior = select.value;
  const enabled = items.filter(a => a.enabled);
  select.replaceChildren(...enabled.map(a => new Option(a.name,a.name)));
  if (enabled.some(a=>a.name===prior)) select.value=prior;
  select.disabled = !enabled.length;
  $("accountCount").textContent = items.length + " 个账户";
  $("accountList").replaceChildren(...items.map(a => {
    const row = document.createElement("div");
    row.textContent = a.name + " · " + a.id + (a.enabled ? " · 已启用" : " · 已停用");
    return row;
  }));
}
function inbox(items) {
  const list = $("inbox");
  list.replaceChildren();
  for (const item of items) {
    const row = document.createElement("article");
    row.className = "panel";
    row.textContent = item.owner + " · " + item.id.slice(0,8) +
      (item.state==="OVER_BUDGET" ? " · 超出预算" : " · 服务已入队，待本机批准");
    row.append(document.createElement("br"));
    button(row, "查看校样", () => send("review", {id:item.id}));
    button(row, "拒收", () => send("rejectIncoming", {id:item.id}));
    list.append(row);
  }
}
async function review(e, frozen, legacy) {
  try {
    const {height,packed,layout,native}=frozen || await renderIncoming(e,legacy);
    const canvas=native ? deviceProof(unpack64(native),height) : image(384,height,expand(unpack64(packed),384,height));
    const host = viewer(canvas, "助手来信 · 待确认", e.agent_id+" · "+canvas.width+" × "+canvas.height+" 像素");
    button(host,"确认并留档",()=>send("approveIncoming", {
      id:e.job_id, hash:e.content_hash, height, packed, layout, native
    }),true);
    button(host,"拒收",()=>send("rejectIncoming",{id:e.job_id}));
  } catch (ex) { error(ex.message); }
}
const button = (host, label, fn, primary = false) => {
  const node = document.createElement("button");
  node.className = primary ? "primary" : "btn";
  node.textContent = label;
  node.onclick = fn;
  host.append(node);
};
function actions(host, params, history) {
  button(host, "保存 PNG", () => send("png", params), true);
  button(host, "保存 JPG", () => send("jpg", params));
  if (history) {
    button(host, "分享图片", () => send("share", params));

  }
}
function viewer(canvas, title, info) {
  $("viewTitle").textContent = title;
  $("info").textContent = info;
  $("picture").replaceChildren(canvas);
  $("picture").scrollTop = 0;
  $("actions").replaceChildren();
  $("viewError").textContent = "";
  $("viewer").showModal();
  return $("actions");
}
async function showDraft(print, sample) {
  try {
    const { canvas, request } = await plate(sample ? comparison(sample) : editor.record());
    const host = viewer(
      canvas,
      sample ? "字号试纸 "+sample+" · 未确认" : print ? "内容校样 · 未确认" : "导出电子版 · 草稿",
      "1248 × " + canvas.height + " 点 · C2 约 "+(request.height*3*25.4/300).toFixed(1)+" mm",
    );
    actions(host, request, false);
    if (print && request.layout.body_present)
      button(host, "确认打印", () => send("print", request), true);
    if (print && !request.layout.body_present)
      $("viewError").textContent = "请填写正文后再打印。";
  } catch (e) {
    error(e.message);
  }
}
let generation, expandedId=null;
function setExpanded(id) {
  expandedId=id;
  for(const card of $("historyList").children) {
    const open=card.dataset.id===id;
    card.querySelector(".archiveBody").hidden=!open;
    const arrow=card.querySelector(".archiveArrow");
    arrow.setAttribute("aria-expanded",String(open));
    arrow.textContent=open?"⌃":"⌄";
    arrow.setAttribute("aria-label",open?"收起操作":"展开操作");
  }
}
function archiveField(item,field) {
  const title=field==="archive_title", control=document.createElement(title?"input":"textarea");
  control.className=title?"archiveTitle":"archiveNote";
  control.maxLength=title?64:600;
  control.dataset.field=field;
  control.setAttribute("aria-label",title?"纸条名称":"本地备注");
  control.placeholder=title?"未命名纸条":"添加本地备注…";
  control.defaultValue=control.value=item[field]||"";
  control.onchange=()=>{
    if(control.value===control.defaultValue) return;
    $("historyMessage").textContent="正在保存…";
    send("archiveEdit",{id:item.id,field,value:control.value});
  };
  control.onkeydown=e=>{
    if(e.isComposing) return;
    if(title && e.key==="Enter") control.blur();
    if(e.key==="Escape") {control.value=control.defaultValue;control.blur();}
  };
  return control;
}
export function leaveHistory() {
  generation = null;
}
export function historyPage(more = false) {
  generation = crypto.randomUUID();
  $("historyMessage").textContent = more ? "正在加载更多…" : "正在刷新收藏册…";
  send("history", { offset: more ? offset : 0, generation });
}
document.addEventListener("visibilitychange", () => {
  if (document.hidden) leaveHistory();
  else if (port && !$("history").hidden) historyPage();
});
function describe(item) {
  return [
    item.source === "remote" ? "远端助手" : "本地",
    states[item.state] || item.state,
    item.physicalRows ? "发送约 " + (item.physicalRows * 25.4 / item.physicalDpi).toFixed(1) + " mm" :
      (item.width>384 ? "原档 " : "逻辑稿 ") + Math.ceil(item.height * 25.4 / item.dpi) + " mm",
  ].join(" · ");
}
function historyItems({ items, more, pending, generation: token, offset: start, error }) {
  if (!generation || token !== generation || $("history").hidden) return;
  leaveHistory();
  if (error) {
    $("historyMessage").textContent = "刷新失败，请重新打开收藏册。";
    return;
  }
  const fragment = document.createDocumentFragment();
  $("historyMessage").textContent = "";
  const host = $("historyList");
  $("more").hidden = !more;
  $("pendingHint").textContent = pending
    ? pending + " 张待处理"
    : "暂无等待中的任务";
  if (!start && !items.length)
    $("historyMessage").textContent = "确认打印后，第一张纸条会收藏在这里。";
  for (const item of items) {
    const card = document.createElement("article"),
      top = document.createElement("div"),
      details = document.createElement("div");
    card.className = "panel";
    top.className = "flex archiveTop";
    card.dataset.id=item.id;
    const bodyPanel=document.createElement("div"), arrow=document.createElement("button");
    bodyPanel.className="archiveBody";
    arrow.className="archiveArrow";
    top.onclick=e=>{
      if(e.target.closest("input")) return;
      setExpanded(expandedId===item.id?null:item.id);
    };
    const key = { id: item.id };
    if (item.thumb) top.append(image(96, item.rows, unpack64(item.thumb)));
    details.className = "grow";
    const time = document.createElement("div");
    time.className = "muted";
    time.textContent = new Date(item.created).toLocaleString();
    details.append(archiveField(item,"archive_title"),time, describe(item));
    bodyPanel.append(archiveField(item,"archive_note"));
    if(item.annotationError) bodyPanel.append("本地整理记录无法读取，原图不受影响。");
    const receipt=document.createElement("div");
    receipt.className="muted";
    const lines=[];
    if(item.approvedBy && item.approvedBy!=="none") lines.push(item.approvedBy==="direct"?"本机策略批准":"本机用户批准");
    if(item.ack) lines.push("蓝牙协议已确认接收");
    if(item.state==="UNCERTAIN") lines.push("结果不明，请核对实物，勿重复发送");
    if(item.seenAt) lines.push("人工已见纸条 "+new Date(item.seenAt).toLocaleString()+(item.note?" · "+item.note:""));
    receipt.textContent=lines.join(" · ");
    bodyPanel.append(receipt);
    if(item.deviceSha256) {
      const audit=document.createElement("details"), summary=document.createElement("summary");
      summary.textContent="点阵信息";
      const sizes=[...new Set((item.text_metrics||[]).map(m=>m.dots))].join(" / ")||item.size;
      audit.append(summary,[item.adaptation,item.renderer_id,item.font_id,item.font_status,
        sizes && sizes+" 点",item.coverage_threshold ? "覆盖率 ≥ "+item.coverage_threshold+"/255" : item.threshold && "阈值 "+item.threshold,"SHA-256 "+item.deviceSha256].filter(Boolean).join(" · "));
      bodyPanel.append(audit);
    }
    if (item.diagnostic || item.state==="UNCERTAIN") {
      const diag=document.createElement("details"), summary=document.createElement("summary");
      summary.textContent="发送诊断";
      diag.append(summary);
      const d=item.diagnostic;
      const body=document.createElement("div");
      body.style.cssText="white-space:pre-wrap;overflow-wrap:anywhere";
      body.textContent="设备协议无法判断是否缺纸。\n"+(d ?
        "已写 "+d.written+"/"+d.frames+" 帧 · 数据 ACK "+d.ack_0x1b+"/"+d.frames_0x1b+
        " · 等待 "+(d.waited_ms/1000).toFixed(1)+" 秒\n"+JSON.stringify(d,null,2) :
        "此任务没有逐帧诊断记录。");
      diag.append(body);
      bodyPanel.append(diag);
    }
    top.append(details,arrow);
    card.append(top,bodyPanel);
    function group(title) {
      const label=document.createElement("strong"), box=document.createElement("div");
      label.textContent=title;
      box.className="two";
      bodyPanel.append(label,box);
      return box;
    }
    if (item.thumbMissing) details.append(" · 缩略图不可用");
    if(!item.deviceSha256 && item.adaptation==="device_native_text_3x_v1") bodyPanel.append("原生文字");
    if (item.missing) details.append(" · 存档缺失或损坏");
    else if (item.deleted) details.append(" · 电子档已删除");
    else {
      const view=group("查看"), save=group("保存与分享"), buttons=group("任务操作");
      button(view, "查看成品", () => send("view", key));
      if (item.physicalRows) {
        button(view,"查看发送点阵",()=>send("physicalView",key));
        for(const [action,label] of [["png","发送版 PNG"],["jpg","发送版 JPG"],["share","分享发送版"]])
          button(save,label,()=>send(action,{...key,device:true}));
      }
      actions(save, key, true);
      const output=group("打印 · 需再次确认");
      output.classList.add("archivePrint");
      button(output,"重新打印",()=>send("reprint",key));
      if (item.state==="AWAITING_CONFIRMATION")
        button(buttons,"按当前设备重新确认",()=>send("regenerate",key));
      button(buttons,"助手读图授权",()=>send("localGrant",key));
      if (
        item.state === "READY_TO_PRINT" ||
        item.state === "WAITING_FOR_PRINTER"
      )
        button(output, "发送原任务", () => send("resume", key));
      if (!item.seenAt && ["DEVICE_ACCEPTED", "UNCERTAIN"].includes(item.state))
        button(buttons, "我已看到纸条", () => send("paper", key));
    }
    fragment.append(card);
  }
  if (start) host.append(fragment);
  else host.replaceChildren(fragment);
  setExpanded([...host.children].some(c=>c.dataset.id===expandedId)?expandedId:null);
  offset = start + items.length;
}
export function setupHost(ed) {
  editor = ed;
  for (const id of ["localAccounts","localPort","localCopy","directAdmin","directStop"]) $(id).onclick = () => send(id);
  $("bearerAccounts").onclick = () => send("localAccounts");
  $("bearerCopy").onclick = () => send("bearerCopy");
  $("accountAdmin").onclick = () => send("localAccounts");
  for(const id of ["cloudRetry","cloudCopy","oauthAdmin"]) $(id).onclick=()=>send(id);
  $("tunnelSwitch").onclick = () => send("localProvider");
  $("export").onclick = () => showDraft(false);
  $("proof").onclick = () => showDraft(true);
  for (const button of document.querySelectorAll("[data-sample]"))
    button.onclick=()=>showDraft(true,button.dataset.sample);
  $("more").onclick = () => historyPage(true);
  $("replace").disabled =
    location.origin !== "https://appassets.androidplatform.net";
  document
    .querySelectorAll(".close")
    .forEach((b) => (b.onclick = () => b.closest("dialog").close()));
  if (port) send("status");
}
// The Activity transfers one port exclusively to the fixed main document.
window.addEventListener("message", (event) => {
  if (
    location.href !== "https://appassets.androidplatform.net/index.html" ||
    !event.isTrusted ||
    event.source ||
    event.data !== "mailbox-v2" ||
    event.ports.length !== 1 ||
    port
  )
    return;
  port = event.ports[0];
  port.onmessage = (e) => {
    const msg = JSON.parse(e.data);
    switch (msg.type) {
      case "font": editor.installFont(msg.data); break;
      case "endpoint": endpoint(msg); break;
      case "accounts": accounts(msg.items); break;
      case "inbox": inbox(msg.items); break;
      case "review": review(msg.envelope,msg.frozen,msg.legacyLayout); break;
      case "status":
        status(msg);
        break;
      case "error":
        error(msg.reason);
        break;
      case "archiveSaved": {
        const card=[...$("historyList").children].find(c=>c.dataset.id===msg.id);
        const control=card?.querySelector('[data-field="'+msg.field+'"]');
        if(control && document.activeElement!==control) control.defaultValue=control.value=msg.value;
        $("historyMessage").textContent="已保存到本机";
        break;
      }
      case "history":
        historyItems(msg);
        break;
      case "updated":
        $("viewer").close();
        document.querySelector('[data-page="history"]').click();
        break;
      case "view": {
        const c = image(
          msg.width || 384,
          msg.height,
          expand(unpack64(msg.packed), msg.width || 384, msg.height),
        );
        const actionsHost = viewer(
          c,
          msg.width>384 ? "历史实体打印预览" : "逻辑稿 · 电子成品",
          new Date(msg.created).toLocaleString() +
            " · "+ (msg.width || 384) +" × " +
            msg.height +
            " · " +
            describe(msg),
        );
        actions(actionsHost, { id: msg.id }, true);
        button(actionsHost, "重新打印", () => send("reprint", {id:msg.id}));
        button(actionsHost, "删除电子档", () => send("delete", { id: msg.id }));
        break;
      }
      default:
        error("无法识别本机响应");
    }
  };
  send("status");
});
