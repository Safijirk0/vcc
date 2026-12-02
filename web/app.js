/* VCC — Virtual Computer Controller, веб-пульт */
(() => {
  "use strict";

  const $ = (id) => document.getElementById(id);

  const state = {
    token: (localStorage.getItem("vcc.token") || "").trim().toUpperCase(),
    online: false,
    checking: true,
    status: null,
    pending: null,
    latency: null,
    busy: false,
    inflight: false,
    authPromptShown: false,
    settingsOpen: false,
    lastError: "",
    installPrompt: null,
    pollTimer: null,
  };

  const els = {
    statusCard: $("statusCard"),
    statusDot: $("statusDot"),
    statusText: $("statusText"),
    latencyText: $("latencyText"),
    hostText: $("hostText"),
    metaText: $("metaText"),
    powerRing: $("powerRing"),
    btnPower: $("btnPower"),
    powerLabel: $("powerLabel"),
    powerHint: $("powerHint"),
    pendingCard: $("pendingCard"),
    pendingTitle: $("pendingTitle"),
    pendingText: $("pendingText"),
    btnCancel: $("btnCancel"),
    btnRestart: $("btnRestart"),
    btnSleep: $("btnSleep"),
    btnLock: $("btnLock"),
    btnSettings: $("btnSettings"),
    versionText: $("versionText"),
    btnInstall: $("btnInstall"),
    settingsOverlay: $("settingsOverlay"),
    btnCloseSettings: $("btnCloseSettings"),
    tokenInput: $("tokenInput"),
    agentAddress: $("agentAddress"),
    testResult: $("testResult"),
    btnTest: $("btnTest"),
    btnSaveToken: $("btnSaveToken"),
    confirmOverlay: $("confirmOverlay"),
    confirmTitle: $("confirmTitle"),
    confirmText: $("confirmText"),
    btnConfirmNo: $("btnConfirmNo"),
    btnConfirmYes: $("btnConfirmYes"),
    toast: $("toast"),
  };

  let toastTimer = null;
  let confirmCallback = null;

  // ------------------------------------------------------------------
  // Утилиты
  // ------------------------------------------------------------------

  function toast(message, isError = false) {
    els.toast.textContent = message;
    els.toast.classList.toggle("error", !!isError);
    els.toast.classList.add("show");
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => els.toast.classList.remove("show"), 3400);
  }

  function formatUptime(seconds) {
    const s = Math.max(0, Number(seconds) || 0);
    const d = Math.floor(s / 86400);
    const h = Math.floor((s % 86400) / 3600);
    const m = Math.floor((s % 3600) / 60);
    if (d > 0) return `${d} д ${h} ч`;
    if (h > 0) return `${h} ч ${m} мин`;
    return `${m} мин`;
  }

  function shortOs(os) {
    if (!os) return "";
    if (os.indexOf("Windows-") === 0) {
      const parts = os.split("-");
      return parts.length > 1 ? `Windows ${parts[1]}` : "Windows";
    }
    return String(os).split("-")[0];
  }

  function primaryMac(status) {
    if (!status || !Array.isArray(status.macs) || !status.macs.length) return null;
    return status.macs.find((m) => m.primary) || status.macs[0];
  }

  async function api(path, options = {}) {
    const headers = Object.assign({ Accept: "application/json" }, options.headers || {});
    if (state.token) headers["X-VCC-Token"] = state.token;
    if (options.body) headers["Content-Type"] = "application/json";

    let response;
    try {
      response = await fetch(path, {
        method: options.method || "GET",
        headers,
        body: options.body,
        cache: "no-store",
      });
    } catch (err) {
      const e = new Error("Нет связи с агентом VCC");
      e.code = 0;
      throw e;
    }

    let data = null;
    try {
      data = await response.json();
    } catch (err) {
      data = null;
    }

    if (!response.ok || (data && data.ok === false)) {
      let message = (data && data.error) || "Ошибка связи с агентом";
      if (response.status === 401) message = "Неверный код доступа";
      if (response.status === 429) message = "Слишком много попыток. Подождите минуту.";
      const e = new Error(message);
      e.code = response.status;
      throw e;
    }
    return data || {};
  }

  // ------------------------------------------------------------------
  // Состояние и отрисовка
  // ------------------------------------------------------------------

  function setDot(kind) {
    els.statusDot.className = "dot" + (kind ? " " + kind : "");
  }

  function render() {
    const s = state.status;
    const mac = primaryMac(s);
    const pending = state.pending;

    els.statusCard.classList.toggle("is-online", state.online);
    els.powerRing.classList.toggle("offline", !state.online);
    els.powerRing.classList.toggle("busy", state.busy);

    if (!state.token) {
      setDot("offline");
      els.statusText.textContent = "Не подключено";
      els.latencyText.textContent = "";
      els.hostText.textContent = "Код доступа не задан";
      els.metaText.textContent = "Нажмите на шестерёнку и введите код из pairing.txt";
      els.powerLabel.textContent = "Подключить";
      els.powerHint.textContent = "Введите код доступа к агенту VCC";
      els.versionText.textContent = "VCC";
    } else if (state.checking) {
      setDot("checking");
      els.statusText.textContent = "Проверка связи…";
      els.latencyText.textContent = "";
      els.hostText.textContent = location.host || "—";
      els.metaText.textContent = "Ожидание ответа агента";
      els.powerLabel.textContent = "Подключение…";
      els.powerHint.textContent = "Проверяем связь с агентом VCC";
      els.versionText.textContent = "VCC";
    } else if (state.online && s) {
      setDot("online");
      els.statusText.textContent = "ПК в сети";
      els.latencyText.textContent = state.latency != null ? `${state.latency} мс` : "";
      els.hostText.textContent = `${s.name || "ПК"}${mac ? " · " + mac.ip : ""}`;
      const bits = [];
      if (s.os) bits.push(shortOs(s.os));
      if (s.uptime_sec) bits.push("работает " + formatUptime(s.uptime_sec));
      if (s.dry_run) bits.push("режим теста");
      els.metaText.textContent = bits.join(" · ");
      els.powerLabel.textContent = "Выключить";
      els.powerHint.textContent = `Нажмите, чтобы выключить ПК · задержка ${s.shutdown_delay ?? 15} с`;
      els.versionText.textContent = `VCC Agent ${s.version || ""}`.trim();
    } else {
      setDot("offline");
      els.statusText.textContent = "ПК не в сети";
      els.latencyText.textContent = "";
      els.hostText.textContent = location.host || "Агент не отвечает";
      els.metaText.textContent = state.lastError || "Проверьте, что ПК включён и агент запущен";
      els.powerLabel.textContent = "Включить";
      els.powerHint.textContent = "ПК выключен или недоступен";
      els.versionText.textContent = "VCC";
    }

    const actionsDisabled = !state.online || state.busy;
    els.btnRestart.disabled = actionsDisabled;
    els.btnSleep.disabled = actionsDisabled;
    els.btnLock.disabled = actionsDisabled;

    if (pending && state.online) {
      els.pendingCard.classList.remove("hidden");
      els.pendingTitle.textContent = pending.label || "Выключение";
      els.pendingText.textContent = `через ${pending.seconds_left} с`;
      els.btnCancel.disabled = state.busy;
    } else {
      els.pendingCard.classList.add("hidden");
    }
  }

  async function fetchStatus() {
    if (state.inflight) return;
    if (!state.token) {
      state.checking = false;
      state.online = false;
      state.status = null;
      state.pending = null;
      render();
      return;
    }

    state.inflight = true;

    const started = performance.now();
    try {
      const data = await api("/api/status");
      state.online = true;
      state.status = data;
      state.pending = data.pending || null;
      state.latency = Math.round(performance.now() - started);
      state.lastError = "";
      state.authPromptShown = false;
    } catch (err) {
      state.online = false;
      state.status = null;
      state.pending = null;
      state.latency = null;
      state.lastError = err.message;
      if (err.code === 401 && !state.authPromptShown) {
        state.authPromptShown = true;
        openSettings("Неверный код доступа. Проверьте код в pairing.txt.");
      }
    } finally {
      state.checking = false;
      state.inflight = false;
      render();
    }
  }

  // ------------------------------------------------------------------
  // Команды
  // ------------------------------------------------------------------

  async function power(action) {
    if (state.busy) return;
    state.busy = true;
    render();
    try {
      const data = await api("/api/power", {
        method: "POST",
        body: JSON.stringify({ action }),
      });
      toast(data.message || "Команда отправлена");
    } catch (err) {
      toast(err.message, true);
      if (err.code === 401) openSettings("Неверный код доступа. Проверьте код в pairing.txt.");
    } finally {
      state.busy = false;
      render();
      setTimeout(fetchStatus, 700);
    }
  }

  function ask(options) {
    els.confirmTitle.textContent = options.title || "Подтверждение";
    els.confirmText.textContent = options.text || "";
    els.btnConfirmYes.textContent = options.confirmLabel || "Подтвердить";
    els.btnConfirmYes.className = "btn " + (options.danger ? "danger" : "primary");
    els.btnConfirmNo.classList.toggle("hidden", !!options.hideCancel);
    confirmCallback = typeof options.onConfirm === "function" ? options.onConfirm : null;
    els.confirmOverlay.classList.remove("hidden");
  }

  function closeConfirm() {
    els.confirmOverlay.classList.add("hidden");
    confirmCallback = null;
  }

  function onPowerClick() {
    if (state.busy) return;
    if (!state.token || state.lastError === "Неверный код доступа") {
      openSettings();
      return;
    }
    if (!state.online) {
      ask({
        title: "Включить компьютер?",
        text:
          "Браузер не умеет отправлять Wake-on-LAN. Откройте Android-приложение VCC — " +
          "там кнопка «Включить» отправит магический пакет на сетевую карту ПК. " +
          "Телефон должен быть в той же Wi-Fi сети, а на ПК должен быть настроен Wake-on-LAN " +
          "(скрипт setup-wol.ps1 и включение в BIOS).",
        confirmLabel: "Понятно",
        hideCancel: true,
      });
      return;
    }
    const delay = (state.status && state.status.shutdown_delay) || 15;
    ask({
      title: "Выключить компьютер?",
      text: `Команда будет выполнена через ${delay} секунд. В течение этого времени выключение можно отменить.`,
      confirmLabel: "Выключить",
      danger: true,
      onConfirm: () => power("shutdown"),
    });
  }

  // ------------------------------------------------------------------
  // Настройки
  // ------------------------------------------------------------------

  function openSettings(message) {
    els.tokenInput.value = state.token;
    els.agentAddress.textContent = location.host || "—";
    els.testResult.textContent = message || "";
    els.testResult.className = "test-result" + (message ? " err" : "");
    els.settingsOverlay.classList.remove("hidden");
    state.settingsOpen = true;
    setTimeout(() => {
      els.tokenInput.focus();
      els.tokenInput.select();
    }, 80);
  }

  function closeSettings() {
    els.settingsOverlay.classList.add("hidden");
    state.settingsOpen = false;
  }

  async function testConnection() {
    const token = els.tokenInput.value.trim().toUpperCase();
    if (!token) {
      els.testResult.textContent = "Введите код доступа.";
      els.testResult.className = "test-result err";
      return;
    }
    els.btnTest.disabled = true;
    els.testResult.textContent = "Проверяю связь…";
    els.testResult.className = "test-result";
    try {
      const response = await fetch("/api/status", {
        headers: { "X-VCC-Token": token, Accept: "application/json" },
        cache: "no-store",
      });
      let data = null;
      try {
        data = await response.json();
      } catch (err) {
        data = null;
      }
      if (response.ok && data && data.ok) {
        const mac = primaryMac(data);
        els.testResult.textContent =
          `Связь есть: ${data.name || "ПК"}${mac ? " · " + mac.ip : ""}` +
          (mac ? ` · MAC ${mac.mac}` : "") + ". Нажмите «Сохранить».";
        els.testResult.className = "test-result ok";
      } else if (response.status === 401) {
        els.testResult.textContent = "Неверный код доступа.";
        els.testResult.className = "test-result err";
      } else {
        els.testResult.textContent = (data && data.error) || `Агент ответил ошибкой ${response.status}.`;
        els.testResult.className = "test-result err";
      }
    } catch (err) {
      els.testResult.textContent = "Нет связи. Проверьте адрес, Wi-Fi и брандмауэр Windows.";
      els.testResult.className = "test-result err";
    } finally {
      els.btnTest.disabled = false;
    }
  }

  function saveToken() {
    const token = els.tokenInput.value.trim().toUpperCase();
    if (token.length < 4) {
      els.testResult.textContent = "Код слишком короткий. Посмотрите pairing.txt.";
      els.testResult.className = "test-result err";
      return;
    }
    state.token = token;
    localStorage.setItem("vcc.token", token);
    state.authPromptShown = false;
    state.checking = true;
    closeSettings();
    render();
    toast("Код сохранён");
    fetchStatus();
  }

  // ------------------------------------------------------------------
  // События
  // ------------------------------------------------------------------

  els.btnPower.addEventListener("click", onPowerClick);
  els.btnSettings.addEventListener("click", () => openSettings());
  els.btnCloseSettings.addEventListener("click", closeSettings);
  els.btnSaveToken.addEventListener("click", saveToken);
  els.btnTest.addEventListener("click", testConnection);
  els.tokenInput.addEventListener("keydown", (event) => {
    if (event.key === "Enter") saveToken();
  });

  els.btnRestart.addEventListener("click", () => {
    ask({
      title: "Перезагрузить компьютер?",
      text: "Все программы будут закрыты. Перезагрузка начнётся с задержкой, её можно отменить.",
      confirmLabel: "Перезагрузить",
      danger: true,
      onConfirm: () => power("restart"),
    });
  });

  els.btnSleep.addEventListener("click", () => {
    ask({
      title: "Перевести ПК в сон?",
      text: "Компьютер перейдёт в сон (на некоторых ПК — в гибернацию). Разбудить его можно кнопкой питания или через Wake-on-LAN.",
      confirmLabel: "В сон",
      onConfirm: () => power("sleep"),
    });
  });

  els.btnLock.addEventListener("click", () => {
    ask({
      title: "Заблокировать компьютер?",
      text: "Сеанс Windows будет заблокирован. Приложения продолжат работать.",
      confirmLabel: "Заблокировать",
      onConfirm: () => power("lock"),
    });
  });

  els.btnCancel.addEventListener("click", () => power("cancel"));

  els.btnConfirmYes.addEventListener("click", () => {
    const callback = confirmCallback;
    closeConfirm();
    if (callback) callback();
  });
  els.btnConfirmNo.addEventListener("click", closeConfirm);

  els.settingsOverlay.addEventListener("click", (event) => {
    if (event.target === els.settingsOverlay) closeSettings();
  });
  els.confirmOverlay.addEventListener("click", (event) => {
    if (event.target === els.confirmOverlay) closeConfirm();
  });

  document.addEventListener("keydown", (event) => {
    if (event.key !== "Escape") return;
    if (!els.confirmOverlay.classList.contains("hidden")) {
      closeConfirm();
    } else if (!els.settingsOverlay.classList.contains("hidden")) {
      closeSettings();
    }
  });

  document.addEventListener("visibilitychange", () => {
    if (!document.hidden) fetchStatus();
  });
  window.addEventListener("online", fetchStatus);

  // ------------------------------------------------------------------
  // Установка PWA
  // ------------------------------------------------------------------

  window.addEventListener("beforeinstallprompt", (event) => {
    event.preventDefault();
    state.installPrompt = event;
    els.btnInstall.classList.remove("hidden");
  });

  els.btnInstall.addEventListener("click", async () => {
    if (!state.installPrompt) return;
    state.installPrompt.prompt();
    try {
      await state.installPrompt.userChoice;
    } catch (err) {
      /* ignore */
    }
    state.installPrompt = null;
    els.btnInstall.classList.add("hidden");
  });

  if (window.matchMedia("(display-mode: standalone)").matches) {
    els.btnInstall.classList.add("hidden");
  }

  // ------------------------------------------------------------------
  // Старт
  // ------------------------------------------------------------------

  function readTokenFromUrl() {
    try {
      const hash = new URLSearchParams(location.hash.replace(/^#/, ""));
      const query = new URLSearchParams(location.search);
      const token = (hash.get("t") || hash.get("token") || query.get("t") || "").trim().toUpperCase();
      if (!token) return;
      state.token = token;
      localStorage.setItem("vcc.token", token);
      const clean = new URL(location.href);
      clean.hash = "";
      clean.searchParams.delete("t");
      history.replaceState(null, "", clean.pathname + (clean.search ? clean.search : ""));
    } catch (err) {
      /* ignore */
    }
  }

  readTokenFromUrl();

  if ("serviceWorker" in navigator && location.protocol.indexOf("http") === 0) {
    window.addEventListener("load", () => {
      navigator.serviceWorker.register("/sw.js").catch(() => {});
    });
  }

  render();
  fetchStatus();

  if (!state.token) {
    setTimeout(() => openSettings("Введите код доступа из файла agent\\pairing.txt."), 350);
  }

  state.pollTimer = setInterval(() => {
    if (!document.hidden) fetchStatus();
  }, 5000);
})();
