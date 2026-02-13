const $ = (id) => document.getElementById(id);

async function api(method, path, body) {
  const res = await fetch(path, {
    method,
    headers: body ? { "Content-Type": "application/json" } : undefined,
    body: body ? JSON.stringify(body) : undefined,
  });
  const text = await res.text();
  let data = null;
  try { data = text ? JSON.parse(text) : null; } catch { data = text; }
  if (!res.ok) {
    const msg = (data && data.message) ? data.message : String(text || res.status);
    throw new Error(msg);
  }
  return data;
}

function show(el, msg, ok = true) {
  if (!el) return;
  el.textContent = msg;
  el.style.color = ok ? "var(--muted)" : "#fecaca";
}

async function loadConfig() {
  const cfg = await api("GET", "/api/v2/config");
  const sip = cfg?.sip || {};
  const net = cfg?.network || {};

  $("sip_server").value = sip.server || "";
  $("sip_operator").value = sip.operator || "";
  $("sip_user").value = sip.username || "";
  $("sip_pass").value = sip.password || "";

  if ($("net_ifname")) $("net_ifname").value = net.interfaceName || "wlan0";
  if ($("net_wifi_pass")) $("net_wifi_pass").value = net.password || "";
  if ($("net_mode")) $("net_mode").value = net.dhcp === false ? "static" : "dhcp";
  if ($("net_ip")) $("net_ip").value = net.ipAddress || "";
  if ($("net_prefix")) $("net_prefix").value = (net.prefixLength ?? 24);
  if ($("net_gateway")) $("net_gateway").value = net.gateway || "";
  if ($("net_dns1")) $("net_dns1").value = net.dns1 || "";
  if ($("net_dns2")) $("net_dns2").value = net.dns2 || "";
  return cfg;
}

async function saveSip() {
  const sip = {
    server: $("sip_server").value.trim(),
    operator: $("sip_operator").value.trim(),
    username: $("sip_user").value.trim(),
    password: $("sip_pass").value,
  };
  await api("PUT", "/api/v2/config/sip", sip);
}

async function saveDevices() {
  const dev = {
    camera: $("dev_camera_select").value,
    microphone: $("dev_mic_select").value,
    speaker: $("dev_spk_select").value,
    playbackGainDb: Number($("dev_volume").value) || 6,
  };
  await api("PUT", "/api/v2/config/devices", dev);
}

async function provisionSip() {
  return await api("POST", "/api/v2/sip/provision");
}

async function testCall() {
  return await api("POST", "/api/v2/call/start");
}

async function sipRegisterNow() {
  return await api("POST", "/api/v2/sip/register");
}

/** Список устройств из Linphone (linphonecsh soundcard list / webcam list) — для выбора в настройках. */
async function linphoneDevices() {
  return await api("GET", "/api/v2/linphone/devices");
}

/** Преобразует ответ Linphone в опции для селектов: value = name (так apply ищет по имени). */
function linphoneDevicesToOptions(ld) {
  const soundcards = (ld?.soundcards || []).map((d) => ({ id: d.name || "", label: d.name || "" }));
  const webcams = (ld?.webcams || []).map((d) => ({ id: d.name || "", label: d.name || "" }));
  return { microphones: soundcards, speakers: soundcards, cameras: webcams };
}

async function linphoneStatus() {
  return await api("GET", "/api/v2/linphone/status");
}

async function linphoneApply() {
  return await api("POST", "/api/v2/linphone/apply");
}

async function networkStatus(ifname) {
  const q = ifname ? ("?ifname=" + encodeURIComponent(ifname)) : "";
  return await api("GET", "/api/v2/network/status" + q);
}

async function wifiScan(ifname) {
  const q = ifname ? ("?ifname=" + encodeURIComponent(ifname)) : "";
  return await api("GET", "/api/v2/network/wifi/scan" + q);
}

async function saveNetwork() {
  const ifname = $("net_ifname")?.value || "wlan0";
  const network = {
    interfaceName: ifname,
    ssid: $("net_wifi_select")?.value || "",
    password: $("net_wifi_pass")?.value || "",
    dhcp: ($("net_mode")?.value || "dhcp") !== "static",
    ipAddress: $("net_ip")?.value?.trim() || "",
    prefixLength: Number($("net_prefix")?.value || 24),
    gateway: $("net_gateway")?.value?.trim() || "",
    dns1: $("net_dns1")?.value?.trim() || "",
    dns2: $("net_dns2")?.value?.trim() || "",
  };
  await api("PUT", "/api/v2/config/network", network);
  return network;
}

async function applyNetwork(network) {
  return await api("POST", "/api/v2/network/apply", network);
}

/** Найти опцию, подходящую под сохранённое значение (точное или вхождение). */
function findMatchingOption(options, currentValue) {
  if (!currentValue || !options?.length) return null;
  const v = currentValue.trim().toLowerCase();
  const exact = options.find((o) => (o.id || "").trim().toLowerCase() === v || (o.label || "").trim().toLowerCase() === v);
  if (exact) return exact.id || exact.label;
  const partial = options.find((o) => {
    const id = (o.id || "").trim().toLowerCase();
    const label = (o.label || "").trim().toLowerCase();
    return id && v.includes(id) || label && v.includes(label) || id && id.includes(v) || label && label.includes(v);
  });
  return partial ? (partial.id || partial.label) : null;
}

function fillSelect(id, options, currentValue) {
  const sel = $(id);
  if (!sel) return;
  sel.innerHTML = "";

  const placeholder = document.createElement("option");
  placeholder.value = "";
  placeholder.textContent = "— выбрать из найденных —";
  sel.appendChild(placeholder);

  const selectedId = findMatchingOption(options, currentValue);

  (options || []).forEach((o) => {
    const opt = document.createElement("option");
    const val = o.id || o.label || "";
    const label = o.label || o.id || "";
    opt.value = val;
    opt.textContent = val === selectedId ? label + " ✓" : label;
    sel.appendChild(opt);
  });

  if (selectedId) {
    const match = Array.from(sel.options).find((x) => x.value === selectedId);
    if (match) sel.value = selectedId;
  }
}

function fillWifiSelect(options, currentSsid, storedSsid) {
  const sel = $("net_wifi_select");
  if (!sel) return;
  sel.innerHTML = "";
  const placeholder = document.createElement("option");
  placeholder.value = "";
  placeholder.textContent = "— выберите Wi-Fi сеть —";
  sel.appendChild(placeholder);

  (options || []).forEach((n) => {
    const opt = document.createElement("option");
    const sec = n.security ? `, ${n.security}` : "";
    opt.value = n.ssid || "";
    opt.textContent = `${n.ssid || "(hidden)"} (${n.signal ?? 0}%${sec})${n.active ? " ✓" : ""}`;
    sel.appendChild(opt);
  });

  const prefer = currentSsid || storedSsid || "";
  if (prefer) sel.value = prefer;
}

function toggleNetworkModeFields() {
  const isStatic = ($("net_mode")?.value || "dhcp") === "static";
  ["net_ip", "net_prefix", "net_gateway", "net_dns1", "net_dns2"].forEach((id) => {
    const el = $(id);
    if (el) el.disabled = !isStatic;
  });
  const isWifi = ($("net_ifname")?.value || "wlan0").startsWith("wlan");
  if ($("net_wifi_select")) $("net_wifi_select").disabled = !isWifi;
  if ($("net_wifi_pass")) $("net_wifi_pass").disabled = !isWifi;
  if ($("btn_scan_wifi")) $("btn_scan_wifi").disabled = !isWifi;
}

function fillNetworkInputsFromStatus(st) {
  if (!st) return;
  if ($("net_ip")) $("net_ip").value = st.ipAddress || "";
  if ($("net_prefix")) $("net_prefix").value = st.prefixLength != null ? st.prefixLength : 24;
  if ($("net_gateway")) $("net_gateway").value = st.gateway || "";
  if ($("net_dns1")) $("net_dns1").value = st.dns1 || "";
  if ($("net_dns2")) $("net_dns2").value = st.dns2 || "";
  if ($("net_mode")) $("net_mode").value = st.dhcp === false ? "static" : "dhcp";
}

async function refreshNetworkSection(cfg, netMsg) {
  const ifname = $("net_ifname")?.value || "wlan0";
  toggleNetworkModeFields();
  const st = await networkStatus(ifname).catch(() => null);
  if (st) fillNetworkInputsFromStatus(st);
  if (ifname.startsWith("wlan")) {
    const nets = await wifiScan(ifname).catch(() => []);
    const storedSsid = cfg?.network?.ssid || "";
    fillWifiSelect(nets, st?.connectedSsid || "", storedSsid);
    show(netMsg, `Интерфейс: ${ifname}. Сетей найдено: ${nets.length}. Текущая: ${st?.connectedSsid || "не подключен"}`);
  } else {
    fillWifiSelect([], "", "");
    show(netMsg, `Интерфейс: ${ifname}. IP: ${st?.ipAddress || "нет"}, gateway: ${st?.gateway || "-"}`);
  }
}

async function waitNetworkIpAndRefresh(ifname, cfg, netMsg, maxAttempts = 10) {
  for (let i = 0; i < maxAttempts; i++) {
    const st = await networkStatus(ifname).catch(() => null);
    if (st) {
      fillNetworkInputsFromStatus(st);
      if (st.ipAddress && st.ipAddress.trim() !== "") {
        if (ifname.startsWith("wlan")) {
          const nets = await wifiScan(ifname).catch(() => []);
          fillWifiSelect(nets, st?.connectedSsid || "", cfg?.network?.ssid || "");
        }
        show(netMsg, `Сеть применена. IP: ${st.ipAddress}`);
        return;
      }
    }
    await new Promise((r) => setTimeout(r, 1500));
  }
  show(netMsg, "Сеть применена. Ожидание IP заняло больше времени, обновите статус через несколько секунд.");
}

async function uploadPlan(file) {
  const fd = new FormData();
  fd.append("file", file);
  const res = await fetch("/api/v2/plan/upload", { method: "POST", body: fd });
  const text = await res.text();
  let data = null;
  try { data = text ? JSON.parse(text) : null; } catch { data = text; }
  if (!res.ok) throw new Error((data && data.message) || text || res.status);
  return data;
}

async function checkSettingsPassword(password) {
  const r = await api("POST", "/api/v2/settings/check-password", { password: password || "" });
  return r && r.ok === true;
}

document.addEventListener("DOMContentLoaded", async () => {
  const modal = $("settings_lock_modal");
  const content = $("settings_content");
  if (modal && content) {
    const pwInput = $("settings_pw_input");
    const pwErr = $("settings_pw_err");
    const pwBtn = $("settings_pw_btn");
    pwBtn.addEventListener("click", async () => {
      pwErr.textContent = "";
      const ok = await checkSettingsPassword(pwInput.value);
      if (ok) {
        modal.style.display = "none";
        content.style.display = "block";
        initSettings();
      } else {
        pwErr.textContent = "Неверный пароль";
      }
    });
    pwInput.addEventListener("keydown", (e) => {
      if (e.key === "Enter") pwBtn.click();
    });
    pwInput.focus();
    return;
  }

  if ($("sip_msg")) initSettings();
});

async function initSettings() {
  const sipMsg = $("sip_msg");
  const devMsg = $("dev_msg");
  const lnMsg = $("ln_msg");
  const netMsg = $("net_msg");
  if (!sipMsg) return;

  try {
    const cfg = await loadConfig();
    const dev = cfg?.devices || {};
    const st = await linphoneStatus();
    if (st?.installed) {
      show(lnMsg, "Linphone: OK (" + (st.linphonecVersion || "installed") + ")");
      const ld = await linphoneDevices();
      const opts = linphoneDevicesToOptions(ld);
      fillSelect("dev_camera_select", opts.cameras, (dev.camera || "").trim());
      fillSelect("dev_mic_select", opts.microphones, (dev.microphone || "").trim());
      fillSelect("dev_spk_select", opts.speakers, (dev.speaker || "").trim());
    } else {
      show(lnMsg, "Linphone: не установлен (нужен пакет linphone-cli)", false);
      fillSelect("dev_camera_select", [], "");
      fillSelect("dev_mic_select", [], "");
      fillSelect("dev_spk_select", [], "");
    }
    const volEl = $("dev_volume");
    const volOut = $("dev_volume_value");
    if (volEl && volOut) {
      const vol = dev.playbackGainDb != null ? Math.max(0, Math.min(12, Number(dev.playbackGainDb))) : 6;
      volEl.value = vol;
      volOut.textContent = vol;
    }

    if ($("net_ifname")) {
      await refreshNetworkSection(cfg, netMsg);
    }
  } catch (e) {
    show(sipMsg, "Не удалось загрузить настройки: " + e.message, false);
  }

  $("btn_save_sip").addEventListener("click", async () => {
    show(sipMsg, "Сохраняю...");
    try {
      await saveSip();
      show(sipMsg, "Сохранено");
      try { await sipRegisterNow(); } catch {}
    } catch (e) {
      show(sipMsg, "Ошибка: " + e.message, false);
    }
  });

  $("btn_get_sip").addEventListener("click", async () => {
    show(sipMsg, "Сохраняю настройки и запрашиваю SIP...");
    try {
      await saveSip();
      const acc = await provisionSip();
      $("sip_user").value = acc?.account || "";
      $("sip_pass").value = acc?.password || "";
      const url = acc?.upstreamUrl ? (" (" + acc.upstreamUrl + ")") : "";
      show(sipMsg, "SIP получен и сохранён" + url + ". Регистрирую…");
      try {
        await sipRegisterNow();
        for (let i = 0; i < 20; i++) {
          await new Promise(r => setTimeout(r, 1000));
          const st = await fetch("/api/v2/sip/status").then(r => r.json());
          if (st?.ok) {
            show(sipMsg, "SIP получен, зарегистрирован");
            return;
          }
          if (st?.message) show(sipMsg, "SIP получен. " + st.message + "…");
        }
        show(sipMsg, "SIP получен. Статус регистрации см. выше.");
      } catch (_) {}
    } catch (e) {
      show(sipMsg, "Ошибка: " + e.message, false);
    }
  });

  $("btn_test_call").addEventListener("click", async () => {
    show(sipMsg, "Пробую позвонить...");
    try {
      const r = await testCall();
      show(sipMsg, (r?.ok ? "OK: " : "ERR: ") + (r?.message || ""), !!r?.ok);
    } catch (e) {
      show(sipMsg, "Ошибка: " + e.message, false);
    }
  });

  const devVolume = $("dev_volume");
  const devVolumeValue = $("dev_volume_value");
  if (devVolume && devVolumeValue) {
    devVolume.addEventListener("input", () => { devVolumeValue.textContent = devVolume.value; });
  }

  $("btn_save_devices").addEventListener("click", async () => {
    show(devMsg, "Сохраняю...");
    try {
      await saveDevices();
      show(devMsg, "Сохранено. Применяю в Linphone...");
      const r = await linphoneApply();
      show(lnMsg, (r?.ok ? "OK: " : "ERR: ") + (r?.message || ""), !!r?.ok);
      show(devMsg, "Готово.");
    } catch (e) {
      show(devMsg, "Ошибка: " + e.message, false);
    }
  });

  const planMsg = $("plan_msg");
  const planFile = $("plan_file");
  if (planMsg && planFile) {
    $("btn_upload_plan").addEventListener("click", async () => {
      const file = planFile.files[0];
      if (!file) {
        show(planMsg, "Выберите файл", false);
        return;
      }
      show(planMsg, "Загружаю...");
      try {
        const r = await uploadPlan(file);
        show(planMsg, r?.message || "План обновлён");
        planFile.value = "";
      } catch (e) {
        show(planMsg, "Ошибка: " + e.message, false);
      }
    });
  }

  $("btn_scan_devices").addEventListener("click", async () => {
    show(devMsg, "Запрашиваю список устройств Linphone...");
    try {
      const cfg = await api("GET", "/api/v2/config");
      const dev = cfg?.devices || {};
      const ld = await linphoneDevices();
      const opts = linphoneDevicesToOptions(ld);
      fillSelect("dev_camera_select", opts.cameras, (dev.camera || "").trim());
      fillSelect("dev_mic_select", opts.microphones, (dev.microphone || "").trim());
      fillSelect("dev_spk_select", opts.speakers, (dev.speaker || "").trim());
      show(devMsg, "Список обновлён (устройства из linphonecsh).");
    } catch (e) {
      show(devMsg, "Ошибка: " + e.message, false);
    }
  });

  if ($("btn_scan_wifi")) {
    $("btn_scan_wifi").addEventListener("click", async () => {
      const ifname = $("net_ifname")?.value || "wlan0";
      if (!ifname.startsWith("wlan")) {
        show(netMsg, "Сканирование доступно только для Wi-Fi (wlan0)", false);
        return;
      }
      show(netMsg, "Сканирую Wi-Fi...");
      try {
        const cfg = await api("GET", "/api/v2/config");
        const st = await networkStatus(ifname).catch(() => null);
        const nets = await wifiScan(ifname);
        fillWifiSelect(nets, st?.connectedSsid || "", cfg?.network?.ssid || "");
        show(netMsg, `Найдено сетей: ${nets.length}`);
      } catch (e) {
        show(netMsg, "Ошибка сканирования: " + e.message, false);
      }
    });
  }

  if ($("net_ifname")) {
    $("net_ifname").addEventListener("change", async () => {
      try {
        const cfg = await api("GET", "/api/v2/config");
        await refreshNetworkSection(cfg, netMsg);
      } catch (e) {
        show(netMsg, "Ошибка чтения сети: " + e.message, false);
      }
    });
  }

  if ($("net_mode")) {
    $("net_mode").addEventListener("change", toggleNetworkModeFields);
  }

  if ($("btn_apply_network")) {
    $("btn_apply_network").addEventListener("click", async () => {
      show(netMsg, "Сохраняю и применяю сеть...");
      try {
        const network = await saveNetwork();
        const r = await applyNetwork(network);
        const ok = !!r?.ok;
        show(netMsg, (ok ? "OK: " : "ERR: ") + (r?.message || ""), ok);
        if (!ok) return;
        show(netMsg, "Настройки применены, получаю актуальный IP...");
        const cfg = await api("GET", "/api/v2/config").catch(() => ({ network }));
        await waitNetworkIpAndRefresh(network.interfaceName || "wlan0", cfg, netMsg, 12);
      } catch (e) {
        show(netMsg, "Ошибка: " + e.message, false);
      }
    });
  }
}

