<script lang="ts">
  import { onMount } from "svelte";
  import { logJavascriptException } from "./javascript-errors";
  import CatalogSettings from "./CatalogSettings.svelte";
  import ReadinessStatus from "./ReadinessStatus.svelte";
  import { compareReleaseVersionsNewestFirst } from "./release-version";
  import { getOperationProgress } from "./installation-progress";
  import {
    command,
    beginInstallationSession,
    finishInstallationSession,
    uploadInstallationLogs,
    recordChoice,
    recordStep,
    subscribe,
    onCloseBlocked,
    onPayloadProgress,
    failure,
    caughtFailure,
    type CatalogState,
    type Release,
    type CachedPayload,
    type PayloadProgress,
    type LogUploadProgress,
    type Action,
    type Dns,
    type InstallOptions,
    type Device,
    type Plan as InstallationPlan,
    type Event,
    type Failure,
  } from "./api";
  type Plan = InstallationPlan & { cunbaRestorationAvailable?: boolean };
  let installationSessionId = $state("");
  let loggingWarning = $state("");
  let logsFolderOpening = $state(false);
  let logsFolderError = $state("");
  let logsUploading = $state(false);
  let logUploadProgress = $state<LogUploadProgress | null>(null);
  let logUploadError = $state("");
  let logUploadComplete = $state(false);
  let sessionStarting = $state(false);
  let screen = $state(0),
    action = $state<Action | null>(null),
    dns = $state<Dns>("keep");
  let devices = $state<Device[]>([]),
    busy = $state(false),
    confirmed = $state(false),
    removeConfirmed = $state(false);
  let plan = $state<Plan | null>(null),
    error = $state<Failure | null>(null),
    events = $state<Event[]>([]);
  let date = $state(""),
    code = $state(""),
    manualDate = $state(false),
    logOpen = $state(false),
    stopRequested = $state(false);
  let outcome = $state<
      "running" | "success" | "warning" | "failed" | "cancelled" | "paused"
    >("running"),
    reportPath = $state("");
  let closeNotice = $state(false),
    eventsReady = $state(false),
    eventError = $state<Failure | null>(null);
  let verificationPending = $state(false);
  let readinessStatus = $state<{
    message: string;
    deadlineUnixMs: number;
  } | null>(null);
  let registrationStatus = $state("");
  let restoreCunba = $state(false);
  let cunbaRestored = $state(false);
  let cunbaConfirmed = $state(false);
  let cunbaRunning = $state(false);
  let cunbaReady = $state(false);
  let cunbaProgress = $state("");
  let voyahTweaksConfirmed = $state(false);
  let voyahTweaksRunning = $state(false);
  let voyahTweaksReady = $state(false);
  let voyahTweaksProgress = $state("");
  $effect(() => {
    if (error && installationSessionId)
      void recordStep("gui-error", { error, screen });
  });
  const cunbaChoice = $derived(
    action === "install" &&
      ["CUNBA_DETECTED", "CUNBA_ROLLBACK_REQUIRED"].includes(error?.code || ""),
  );
  const voyahTweaksChoice = $derived(
    action === "install" &&
      ["VOYAHTWEAKS_DETECTED", "VOYAHTWEAKS_ROLLBACK_REQUIRED"].includes(
        error?.code || "",
      ),
  );
  let completed = $state<string[]>([]),
    current = $state<string | undefined>();
  const stepNoticeTypes = new Set([
    "package-reset",
    "signing-reset-reboot",
    "canbus-removal-started",
    "canbus-backup",
    "canbus-removal-reboot",
    "canbus-conflict-resolved",
  ]);
  const latestStepNotice = $derived.by(() => {
    for (let index = events.length - 1; index >= 0; index--) {
      const event = events[index];
      if (event.stepId === current && stepNoticeTypes.has(event.type)) return event;
    }
  });
  const operationProgress = $derived(
    getOperationProgress(
      plan?.steps ?? [],
      plan?.request.action ?? "install",
      completed,
      current,
    ),
  );
  const currentStage = $derived(
    operationProgress.stages.find((stage) => stage.active) ??
      operationProgress.stages.find((stage) => !stage.completed),
  );
  let canbusNotice = $state(""),
    canbusAnswerPending = $state(false),
    stopMessage = $state("");
  let localPath = $state("");
  let releasePath = $state(""),
    releaseVersion = $state("");
  let catalog = $state<CatalogState | null>(null),
    selectedVersion = $state("");
  let downloadBusy = $state(false),
    downloadProgress = $state<PayloadProgress | null>(null);
  type ReleaseRow = {
    version: string;
    release?: Release;
    cached?: CachedPayload;
  };
  const releaseRows = $derived.by(() => {
    const releases = catalog?.catalog.releases || [];
    const cached = catalog?.cached || [];
    const rows: ReleaseRow[] = releases.map((release) => ({
      version: release.version,
      release,
      cached: cached.find((entry) =>
        entry.path.replaceAll("\\", "/").endsWith("/" + release.payload.sha256),
      ),
    }));
    for (const entry of cached)
      if (!rows.some((row) => row.cached?.path === entry.path))
        rows.push({ version: entry.version, cached: entry });
    return rows.sort((left, right) =>
      compareReleaseVersionsNewestFirst(left.version, right.version),
    );
  });
  const nextBlocked = $derived(
    sessionStarting
      ? "Создаём журнал сессии"
      : busy
        ? downloadBusy
          ? "Дождитесь загрузки релиза"
          : "Дождитесь завершения проверки"
        : !action
          ? "Не выбрано действие"
          : action !== "remove" && !releaseVersion
            ? "Не выбран релиз"
            : !eventsReady
              ? "Журнал установки недоступен"
              : "",
  );
  const downloadPercent = $derived(
    (downloadProgress?.stage === "download" ||
      downloadProgress?.stage === "retry") &&
      downloadProgress.total > 0
      ? Math.min(
          100,
          Math.round((100 * downloadProgress.bytes) / downloadProgress.total),
        )
      : undefined,
  );
  const progressText = $derived(
    downloadProgress?.stage === "retry"
      ? "Связь прервана. Продолжаем загрузку…"
      : downloadProgress?.stage === "verify"
        ? "Проверяем релиз…"
        : downloadProgress?.stage === "extract"
          ? "Распаковываем…"
          : "Скачиваем…",
  );
  function showLog(node: HTMLDialogElement) {
    node.showModal();
    return {
      destroy() {
        node.close();
      },
    };
  }
  const stages = [
    "Выбор действия",
    "Подключение",
    "Проверка",
    "Выполнение",
    "Результат",
  ];
  const operations: {
    id: Action;
    name: string;
    subtitle: string;
    features: string[];
    details: string;
  }[] = [
    {
      id: "install",
      name: "Установка",
      subtitle: "Установить или обновить",
      features: [
        "Сохранение настроек автомобиля",
        "Кнопки руля и два приложения рядом",
        "Окна и штатная клавиатура",
      ],
      details:
        "Установка полного релиза VoyahTune: настройки автомобиля, кнопки руля, разделение экрана, управление окнами и штатная клавиатура.",
    },
    {
      id: "remove",
      name: "Удаление",
      subtitle: "Полная очистка VoyahTune",
      features: [
        "Приложения и их настройки",
        "Системные компоненты",
        "Остатки предыдущих установок",
      ],
      details:
        "Удалим известные компоненты и настройки VoyahTune, восстановим собственные изменения DNS. Журнал и резервные копии на компьютере сохранятся.",
    },
  ];
  const connected = $derived(
    devices.length === 1 && devices[0].state === "device",
  );
  const operationName = $derived(
    ({
      install: "Установка",
      update: "Обновление",
      repair: "Восстановление",
      remove: "Удаление",
    }[plan?.operation || "install"] || "Установка") + " VoyahTune",
  );
  const inventoryName = $derived(
    plan
      ? {
          absent: "VoyahTune не установлен",
          complete: `VoyahTune · ${plan.inventory.version}`,
          unknown: "Старая сборка: версия не определена",
          partial: "Неполная установка",
          mixed: "Компоненты разных версий",
          remnants: "Остатки предыдущей установки",
        }[plan.inventory.state] || plan.inventory.state
      : "",
  );
  function acceptEvent(event: Event) {
    if (event.type === "runtime-registration-reboot")
      registrationStatus = event.message;
    if (
      ["readiness-progress", "readiness-pending"].includes(event.type) &&
      Number.isFinite(event.data.deadlineUnixMs)
    ) {
      registrationStatus = "";
      readinessStatus = {
        message: event.message,
        deadlineUnixMs: event.data.deadlineUnixMs,
      };
    }
    if (event.type === "cunba-progress") cunbaProgress = event.message;
    if (event.type === "cunba-finished")
      reportPath = event.data.reportPath || "";
    if (event.type === "voyahtweaks-progress")
      voyahTweaksProgress = event.message;
    if (event.type === "voyahtweaks-finished")
      reportPath = event.data.reportPath || "";
    if (
      events.some(
        (e) =>
          e.operationId === event.operationId && e.sequence === event.sequence,
      )
    )
      return;
    events = [...events, event].slice(-1500);
    if (event.type === "canbus-conflict" && event.data.awaitingConfirmation) {
      canbusNotice = event.message;
      canbusAnswerPending = false;
    }
    if (event.type === "canbus-removal-started") {
      canbusNotice = "";
      canbusAnswerPending = false;
    }
    if (["operation-cancelled", "operation-paused"].includes(event.type)) {
      canbusNotice = "";
      error = null;
      stopMessage = event.data.report?.error?.message || event.message;
      outcome = event.type === "operation-paused" ? "paused" : "cancelled";
      screen = 4;
      busy = false;
      reportPath = event.data.reportPath || "";
    }
    if (event.type === "step-started") current = event.stepId;
    if (event.type === "step-completed" && event.stepId === "cunba-restore")
      cunbaRestored = true;
    if (
      event.type === "step-completed" &&
      event.stepId &&
      !completed.includes(event.stepId)
    )
      completed = [...completed, event.stepId];
    if (event.type === "operation-failed") {
      canbusNotice = "";
      error = event.data.report?.error || failure(event.message);
      verificationPending = error?.code === "READINESS_UNCONFIRMED";
      outcome = "failed";
      screen = 4;
      busy = false;
      reportPath = event.data.reportPath || "";
    }
    if (
      event.type === "operation-completed" ||
      event.type === "operation-completed-with-warning"
    ) {
      verificationPending = false;
      canbusNotice = "";
      error = null;
      outcome =
        event.type === "operation-completed-with-warning"
          ? "warning"
          : "success";
      screen = 4;
      busy = false;
      reportPath = event.data.reportPath || "";
    }
  }
  async function recoverEvents() {
    try {
      for (const event of await command<Event[]>("operation_events"))
        acceptEvent(event);
    } catch (e) {
      eventError = caughtFailure(e);
    }
  }
  onMount(() => {
    const loggingFailed = (event: globalThis.Event) => {
      loggingWarning = (event as CustomEvent<string>).detail;
    };
    window.addEventListener("installation-log-error", loggingFailed);
    let disposed = false,
      unsubscribe = () => {},
      unsubscribeClose = () => {},
      unsubscribeDownload = () => {};
    onPayloadProgress((p) => (downloadProgress = p))
      .then((off) => {
        if (disposed) off();
        else unsubscribeDownload = off;
      })
      .catch((e) => (error = caughtFailure(e)));
    onCloseBlocked(() => (closeNotice = true))
      .then((off) => {
        if (disposed) off();
        else unsubscribeClose = off;
      })
      .catch((e) => (eventError = caughtFailure(e)));
    subscribe(acceptEvent)
      .then((off) => {
        if (disposed) off();
        else {
          unsubscribe = off;
          eventsReady = true;
        }
      })
      .catch((e) => {
        eventError = {
          code: "EVENTS_UNAVAILABLE",
          message: "Не удалось подключить журнал и прогресс установки",
          detail: caughtFailure(e).message,
          nextAction:
            "Перезапустите установщик. Установка не начнётся без подключения журнала.",
          retryable: false,
        };
      });
    updateCode();
    updateCatalog(true);
    return () => {
      disposed = true;
      window.removeEventListener("installation-log-error", loggingFailed);
      unsubscribe();
      unsubscribeClose();
      unsubscribeDownload();
    };
  });
  async function updateCatalog(refresh: boolean) {
    busy = true;
    if (refresh) error = null;
    try {
      catalog = await command<CatalogState>("release_catalog", { refresh });
    } catch (e) {
      error = caughtFailure(e);
    } finally {
      busy = false;
    }
  }
  function selectInfo(info: {
    manifest: { releaseVersion: string };
    payloadRoot: string;
  }) {
    releaseVersion = info.manifest.releaseVersion;
    releasePath = info.payloadRoot;
    plan = null;
    confirmed = false;
  }
  async function loadRelease(path = localPath) {
    await recordChoice("local-release-selected", { path });
    busy = true;
    downloadBusy = true;
    downloadProgress = null;
    error = null;
    try {
      selectInfo(await command("release_info", { path }));
    } catch (e) {
      error = caughtFailure(e);
      await finishBlockedPreparation(error);
    } finally {
      downloadBusy = false;
      await updateCatalog(false);
    }
  }
  async function selectRelease(row: ReleaseRow, refresh = false) {
    if (busy) return;
    await recordChoice(
      "release-selected",
      { version: row.version, source: row.cached ? "cache" : "catalog" },
      { version: row.version },
    );
    if (row.release?.compatible === false) {
      error = {
        code: "INSTALLER_UPDATE_REQUIRED",
        message: row.release.incompatibility || "Обновите VoyahTune Installer.",
        detail: "",
        nextAction:
          "Скачайте и запустите требуемую версию установщика или новее.",
        retryable: false,
      };
      await finishBlockedPreparation(error);
      return;
    }
    selectedVersion = row.version;
    if (row.cached?.path === releasePath) {
      releasePath = "";
      releaseVersion = "";
      plan = null;
      confirmed = false;
    }
    if (!row.release && row.cached) {
      await loadRelease(row.cached.path);
      return;
    }
    busy = true;
    downloadBusy = true;
    downloadProgress = null;
    error = null;
    try {
      selectInfo(
        await command("download_payload", {
          version: row.version,
          refresh,
        }),
      );
    } catch (e) {
      error = caughtFailure(e);
      await finishBlockedPreparation(error);
    } finally {
      downloadBusy = false;
      await updateCatalog(false);
    }
  }
  async function deleteRelease(row: ReleaseRow) {
    if (busy || !row.cached?.deletable) return;
    await recordChoice("cached-release-delete", { version: row.version });
    busy = true;
    error = null;
    try {
      const result = await command<{ deselected: boolean }>("delete_payload", {
        path: row.cached?.path,
        version: row.release?.version,
      });
      if (result.deselected || releasePath === row.cached?.path) {
        releasePath = "";
        releaseVersion = "";
        await recordChoice("release-cleared", {}, null);
        plan = null;
        confirmed = false;
      }
    } catch (e) {
      error = caughtFailure(e);
    } finally {
      await updateCatalog(false);
    }
  }
  async function openLink(url: string) {
    try {
      await command("open_release_link", { url });
    } catch (e) {
      error = caughtFailure(e);
    }
  }
  async function cancelDownload() {
    await recordChoice("download-cancelled", {});
    try {
      await command("cancel");
    } catch (e) {
      error = caughtFailure(e);
    }
  }
  async function updateCode() {
    try {
      const c = await command<{ code: string; date: string }>(
        "engineering_code",
        { date: manualDate ? date : null },
      );
      code = c.code;
      date = c.date;
    } catch (e) {
      error = caughtFailure(e);
    }
  }
  async function ensureInstallationSession() {
    if (action !== "install") return;
    installationSessionId = await beginInstallationSession();
  }
  async function finishBlockedPreparation(reason: Failure) {
    await finishSession("error", {
      ...reason,
      displayTitle: reason.message,
      source: "gui",
    });
  }
  async function finishSession(
    status: "success" | "error",
    reason: unknown = null,
  ) {
    sessionStarting = true;
    try {
      await finishInstallationSession(status, reason);
    } catch (caught) {
      loggingWarning = caughtFailure(caught).message;
    } finally {
      sessionStarting = false;
    }
  }
  async function choose(value: Action) {
    if (sessionStarting) return;
    sessionStarting = true;
    try {
      if (value === "install") {
        installationSessionId = await beginInstallationSession();
        await recordChoice(
          "action-selected",
          { action: value },
          releaseVersion ? { version: releaseVersion } : undefined,
          dns,
        );
      } else {
        await recordChoice("action-selected", { action: value });
        await finishSession("error", {
          code: "ACTION_CHANGED",
          message: "Пользователь переключился с установки на удаление",
          source: "user",
        });
        installationSessionId = "";
      }
      cunbaReady = false;
      cunbaConfirmed = false;
      voyahTweaksReady = false;
      voyahTweaksConfirmed = false;
      action = value;
      plan = null;
      confirmed = false;
      error = null;
    } catch (caught) {
      error = caughtFailure(caught);
    } finally {
      sessionStarting = false;
    }
  }
  async function next() {
    if (nextBlocked) return;
    await ensureInstallationSession();
    screen = 1;
    await refresh();
  }
  async function refresh() {
    busy = true;
    confirmed = false;
    plan = null;
    error = null;
    devices = [];
    try {
      devices = (await command<{ devices: Device[] }>("devices")).devices;
    } catch (e) {
      error = caughtFailure(e);
      await finishBlockedPreparation(error);
    } finally {
      busy = false;
    }
  }
  async function disableCunba() {
    if (!cunbaConfirmed || !connected || busy) return;
    busy = true;
    cunbaRunning = true;
    cunbaReady = false;
    cunbaProgress = "Проверяем состояние Cunba";
    error = null;
    plan = null;
    verificationPending = false;
    try {
      await ensureInstallationSession();
      await recordChoice("cunba-disable-approved", { confirmed: true });
      const result = await command<{ reportPath: string }>("disable_cunba", {
        serial: devices[0].serial,
        confirmed: true,
      });
      reportPath = result.reportPath;
      cunbaReady = true;
      screen = 1;
    } catch (caught) {
      error = caughtFailure(caught);
      await finishSession("error", {
        ...error,
        displayTitle: error.message,
        source: "gui",
      });
    } finally {
      cunbaRunning = false;
      cunbaConfirmed = false;
      busy = false;
    }
  }
  async function stopCunbaInstallation() {
    await recordChoice("cunba-disable-declined", {});
    await finishSession("error", {
      code: "USER_STOPPED",
      message: "Пользователь остановил установку при обнаружении Cunba",
      source: "user",
    });
    error = null;
    plan = null;
    confirmed = false;
    cunbaConfirmed = false;
    cunbaReady = false;
    screen = 0;
  }
  async function continueAfterCunba() {
    await recordChoice("continue-after-cunba", { approved: true });
    cunbaReady = false;
    await refresh();
    if (connected) {
      confirmed = true;
      await review();
    }
  }
  async function disableVoyahTweaks() {
    if (!voyahTweaksConfirmed || !connected || busy) return;
    busy = true;
    voyahTweaksRunning = true;
    voyahTweaksReady = false;
    voyahTweaksProgress = "Проверяем состояние VoyahTweaks";
    error = null;
    plan = null;
    verificationPending = false;
    try {
      await ensureInstallationSession();
      await recordChoice("voyahtweaks-disable-approved", { confirmed: true });
      const result = await command<{ reportPath: string }>(
        "disable_voyahtweaks",
        {
          serial: devices[0].serial,
          confirmed: true,
        },
      );
      reportPath = result.reportPath;
      voyahTweaksReady = true;
      screen = 1;
    } catch (caught) {
      error = caughtFailure(caught);
      await finishSession("error", {
        ...error,
        displayTitle: error.message,
        source: "gui",
      });
    } finally {
      voyahTweaksRunning = false;
      voyahTweaksConfirmed = false;
      busy = false;
    }
  }
  async function stopVoyahTweaksInstallation() {
    await recordChoice("voyahtweaks-disable-declined", {});
    await finishSession("error", {
      code: "USER_STOPPED",
      message: "Пользователь остановил установку при обнаружении VoyahTweaks",
      source: "user",
    });
    error = null;
    plan = null;
    confirmed = false;
    voyahTweaksConfirmed = false;
    voyahTweaksReady = false;
    screen = 0;
  }
  async function continueAfterVoyahTweaks() {
    await recordChoice("continue-after-voyahtweaks", { approved: true });
    voyahTweaksReady = false;
    await refresh();
    if (connected) {
      confirmed = true;
      await review();
    }
  }
  async function review() {
    if (!connected || !confirmed) return;
    busy = true;
    error = null;
    plan = null;
    try {
      await ensureInstallationSession();
      await recordChoice("vehicle-check-requested", {
        serial: devices[0].serial,
        deviceConfirmed: confirmed,
      });
      plan = await command<Plan>("plan", {
        serial: devices[0].serial,
        action,
        dns,
      });
      screen = 2;
      removeConfirmed = false;
      restoreCunba = false;
      cunbaRestored = false;
    } catch (e) {
      error = caughtFailure(e);
      await finishBlockedPreparation(error);
    } finally {
      busy = false;
    }
  }
  async function selectInstallOption(
    option: keyof InstallOptions,
    checkbox: HTMLInputElement,
  ) {
    if (!plan) return;
    const options = { ...plan.request.options, [option]: checkbox.checked };
    checkbox.checked = plan.request.options[option];
    await updateInstallOptions(options, plan.request.restoreTurnSound);
  }
  async function selectTurnSound(restore: boolean) {
    if (!plan) return;
    await updateInstallOptions(plan.request.options, restore);
  }
  async function updateInstallOptions(
    options: InstallOptions,
    restoreTurnSound: boolean,
  ) {
    busy = true;
    error = null;
    try {
      const updated = await command<Plan>("update_install_options", {
        options,
        restoreTurnSound,
      });
      plan = { ...plan, ...updated };
      await recordChoice("installation-options-selected", { options, restoreTurnSound });
    } catch (cause) {
      error = caughtFailure(cause);
    } finally {
      busy = false;
    }
  }
  async function start(verificationOnly = false) {
    if (!eventsReady || !plan || (action === "remove" && !removeConfirmed))
      return;
    if (action === "remove") {
      plan.steps = plan.steps.filter((step) => step.id !== "cunba-restore");
      if (restoreCunba)
        plan.steps.push({
          id: "cunba-restore",
          title: "Восстановление Cunba и проверка после перезагрузки",
        });
    }
    verificationPending = verificationOnly;
    readinessStatus = null;
    registrationStatus = "";
    busy = true;
    error = null;
    canbusNotice = "";
    canbusAnswerPending = false;
    stopMessage = "";
    events = [];
    completed = verificationOnly
      ? plan.steps.filter((step) => step.id !== "verify" && step.id !== "reboot").map((step) => step.id)
      : [];
    current = undefined;
    reportPath = "";
    stopRequested = false;
    outcome = "running";
    cunbaRestored = false;
    cunbaProgress = "";
    screen = 3;
    try {
      await ensureInstallationSession();
      await recordChoice(
        verificationOnly ? "verification-retry" : "plan-approved",
        {
          action,
          dns,
          options: plan.request.options,
          restoreTurnSound: plan.request.restoreTurnSound,
          restoreCunba,
          deviceConfirmed: confirmed,
        },
        undefined,
        dns,
      );
      if (verificationOnly) {
        await command("retry_verification");
      } else {
        await command("apply", {
          request: { ...plan.request, dns, confirmed: true },
          restoreCunba: action === "remove" && restoreCunba,
        });
      }
    } catch (e) {
      error = caughtFailure(e);
      verificationPending = error.code === "READINESS_UNCONFIRMED";
      outcome = "failed";
      screen = 4;
      busy = false;
    } finally {
      await recoverEvents();
      await completeVisibleSession();
    }
  }
  async function resolveCanbus(approved: boolean) {
    await recordChoice("canbus-removal-consent", { approved });
    canbusAnswerPending = true;
    try {
      await command("resolve_canbus_conflict", { approved });
    } catch (e) {
      error = caughtFailure(e);
      canbusAnswerPending = false;
    }
  }
  async function stop() {
    await recordChoice("stop-requested", { step: current });
    try {
      await command("cancel");
      stopRequested = true;
    } catch (e) {
      error = caughtFailure(e);
    }
  }
  async function retry() {
    await ensureInstallationSession();
    await recordChoice("installation-retry", {
      verificationOnly: verificationPending,
    });
    if (verificationPending) {
      await start(true);
      return;
    }
    screen = 1;
    error = null;
    await refresh();
  }
  async function openLogsFolder() {
    if (logsFolderOpening) return;
    logsFolderOpening = true;
    logsFolderError = "";
    try {
      await command<string>("open_logs_folder");
    } catch (caught) {
      logsFolderError = caughtFailure(caught).message;
    } finally {
      logsFolderOpening = false;
    }
  }
  async function uploadLogs() {
    if (logsUploading || !installationSessionId) return;
    logsUploading = true;
    logUploadProgress = null;
    logUploadError = "";
    logUploadComplete = false;
    try {
      logUploadProgress = await uploadInstallationLogs(
        installationSessionId,
        (progress) => (logUploadProgress = progress),
      );
      logUploadComplete = true;
    } catch (caught) {
      logUploadError = caughtFailure(caught).message;
    } finally {
      logsUploading = false;
    }
  }
  async function saveReport() {
    try {
      const path = await command<string>("save_report", { events });
      reportPath = path;
    } catch (e) {
      error = caughtFailure(e);
    }
  }
  async function completeVisibleSession() {
    if (action !== "install" || screen !== 4) return;
    const succeeded = outcome === "success";
    await finishSession(
      succeeded ? "success" : "error",
      succeeded
        ? null
        : {
            ...(error || {}),
            code:
              error?.code ||
              (outcome === "cancelled"
                ? "USER_CANCELLED"
                : "INSTALLATION_INCOMPLETE"),
            message:
              error?.message || stopMessage || "Установка не подтверждена",
            displayTitle: finalTitle(),
            source: "gui",
          },
    );
  }
  function finalTitle() {
    if (outcome === "warning") return "Установка завершена";
    if (outcome === "success") {
      return action === "remove"
        ? "VoyahTune удалён"
        : "VoyahTune готов к работе";
    }
    if (outcome === "cancelled") return "Операция отменена";
    if (outcome === "paused") return "Требуется ваше решение";
    return error?.code === "READINESS_UNCONFIRMED"
      ? "Файлы установлены, готовность не подтверждена"
      : "Не удалось завершить операцию";
  }
</script>

{#snippet logActions()}
  <div class="log-actions">
    <div class="footer-actions">
      <button
        class="button secondary"
        disabled={logsFolderOpening}
        onclick={openLogsFolder}>Открыть папку с логами</button
      >
      <button
        class="button secondary"
        disabled={logsUploading || !installationSessionId}
        onclick={uploadLogs}
        title="Выгрузить журнал текущей установки"
        >{logsUploading ? "Выгружаем логи…" : "Выгрузить логи"}</button
      >
    </div>
    {#if logsUploading || logUploadProgress}
      <div class="log-upload-progress" role="status" aria-live="polite">
        <progress
          aria-label="Выгрузка логов"
          max={logUploadProgress?.totalChunks || 1}
          value={logUploadProgress?.uploadedChunks}
        ></progress>
        <p class="info-note">
          {#if logUploadComplete}
            Выгружено событий: {logUploadProgress?.totalEvents}.
          {:else if logUploadProgress}
            Отправлено пакетов: {logUploadProgress.uploadedChunks} из {logUploadProgress.totalChunks}.
          {:else}
            Подготовка журнала…
          {/if}
        </p>
      </div>
    {/if}
    {#if logUploadError}<p class="info-note" role="alert">
        {logUploadError}
      </p>{/if}
    {#if logsFolderError}<p class="info-note" role="alert">
        {logsFolderError}
      </p>{/if}
  </div>
{/snippet}

<svelte:boundary onerror={(cause) => logJavascriptException("render", cause)}>
  {#snippet failed(cause)}
    <section class="screen" role="alert">
      <h1>Ошибка отображения</h1>
      <p>{failure(cause).message}</p>
      {@render logActions()}
    </section>
  {/snippet}

<div class="installer-window">
  <div class="window-body">
    <aside class="sidebar">
      <div class="brand">VoyahTune<span>Установка на автомобиль</span></div>
      <nav aria-label="Этапы установки">
        <ol>
          {#each stages as stage, i}<li
              class:current={i === screen}
              class:done={i < screen}
              class="nav-item"
              aria-current={i === screen ? "step" : undefined}
            >
              <span class="nav-number">{i < screen ? "✓" : i + 1}</span><span
                class="nav-label">{stage}</span
              >
            </li>{/each}
        </ol>
      </nav>
      <div class="sidebar-bottom">
        <span class="offline-dot"></span> Установка из загруженного релиза<small
          >Установщик {catalog?.installerVersion || "…"}</small
        >
        {#if installationSessionId}<small style="overflow-wrap: anywhere"
            >Сессия: {installationSessionId}</small
          >{/if}
      </div>
    </aside>
    <main id="main" aria-busy={busy && !canbusNotice}>
      <div class="screen">
        {#if loggingWarning}<p class="info-note" role="alert">
            Не удалось записать часть журнала: {loggingWarning}
          </p>{/if}
        {#if screen === 0}
          <div class="screen-heading">
            <span class="eyebrow">НАЧАЛО РАБОТЫ</span>
            <h1>Что вы хотите сделать?</h1>
            <p class="subtitle">
              Выберите набор функций для автомобиля или удалите VoyahTune.
            </p>
          </div>
          <section class="plan-panel release-picker">
            <div class="release-title">
              <h2>
                {releaseVersion
                  ? `Выбран VoyahTune ${releaseVersion}`
                  : "Выберите версию VoyahTune"}
              </h2>
              <div class="catalog-actions">
                <button
                  class="button secondary"
                  disabled={busy || sessionStarting}
                  onclick={() => updateCatalog(true)}>Обновить список</button
                ><CatalogSettings
                  disabled={busy || sessionStarting}
                  onsaved={async () => {
                    catalog = null;
                    await updateCatalog(true);
                  }}
                />
              </div>
            </div>
            {#if catalog?.warning}<p class="info-note">
                {catalog.warning} Скачанные релизы доступны без интернета.
              </p>{/if}
            {#if catalog?.catalogUrl}<p class="info-note">
                Источник: {catalog.catalogUrl}
              </p>{/if}
            {#if catalog?.catalog.generatedAt}<p class="release-date">
                Каталог: {catalog.catalog.generatedAt}
              </p>{/if}
            {#if releaseRows.length}
              <!-- svelte-ignore a11y_no_noninteractive_tabindex (Keyboard users must be able to scroll the release list.) -->
              <div
                class="release-table-scroll"
                tabindex="0"
                role="region"
                aria-label="Доступные релизы"
              >
                <table class="release-table">
                  <thead
                    ><tr
                      ><th scope="col">Релиз</th><th scope="col">Скачан</th><th
                        scope="col">Выбран</th
                      ><th scope="col"><span class="sr-only">Действия</span></th
                      ></tr
                    ></thead
                  >
                  <tbody
                    >{#each releaseRows as row (row.cached?.path || row.version)}
                      {@const selected =
                        !!row.cached &&
                        releasePath === row.cached.path &&
                        !!releaseVersion}
                      <tr class:selected>
                        <td
                          ><div class="release-name">
                            <strong>{row.version}</strong
                            >{#if row.release?.notesUrl}<button
                                class="link-button release-notes"
                                onclick={() => openLink(row.release!.notesUrl)}
                                >Что нового</button
                              >{/if}
                          </div>
                          <span class="release-meta"
                            >{row.release
                              ? `${row.release.publishedAt ? row.release.publishedAt + " · " : ""}${(row.release.payload.size / 1048576).toFixed(1)} МБ`
                              : "Локальный релиз"}</span
                          >
                          {#if row.release?.compatible === false}<span
                              class="release-incompatible"
                              >{row.release.incompatibility ||
                                `Нужен установщик ${row.release.requirements.minInstallerVersion}`}</span
                            >
                            {#each row.release.installerUpdates || [] as update}<button
                                class="link-button"
                                onclick={() => openLink(update.url)}
                                >Установщик {update.version} · {update.platform}</button
                              >{/each}
                          {/if}
                        </td>
                        <td class="release-status"
                          ><span
                            class:teal={!!row.cached}
                            aria-label={row.cached ? "Скачан" : "Не скачан"}
                            >{row.cached ? "✓" : "—"}</span
                          ></td
                        >
                        <td class="release-status"
                          ><span
                            class:teal={selected}
                            aria-label={selected ? "Выбран" : "Не выбран"}
                            >{selected ? "✓" : "—"}</span
                          ></td
                        >
                        <td
                          ><div class="release-actions">
                            <button
                              class="button secondary"
                              aria-label={`Выбрать релиз ${row.version}`}
                              disabled={busy || selected}
                              onclick={() => selectRelease(row)}
                              >{downloadBusy && selectedVersion === row.version
                                ? "Загрузка…"
                                : "Выбрать"}</button
                            >{#if row.release}<button
                                class="button secondary"
                                disabled={busy}
                                onclick={() => selectRelease(row, true)}
                                >Скачать заново</button
                              >{/if}
                            {#if row.cached?.deletable}
                              <button
                                class="button delete-cache"
                                aria-label={`Удалить скачанный релиз ${row.version}`}
                                title="Удалить релиз с компьютера"
                                disabled={busy}
                                onclick={() => deleteRelease(row)}
                                >Удалить</button
                              >
                            {/if}
                          </div></td
                        >
                      </tr>
                    {/each}</tbody
                  >
                </table>
              </div>
            {:else}<p>
                В каталоге пока нет релизов. Откройте локальный ZIP или папку
                релиза.
              </p>{/if}
            {#if downloadBusy}<div class="download-progress">
                <div class="download-meter">
                  <div class="download-label" role="status">
                    <span>{progressText}</span><span
                      >{downloadPercent === undefined
                        ? ""
                        : `${downloadPercent}%`}</span
                    >
                  </div>
                  <progress
                    aria-label={progressText}
                    max="100"
                    value={downloadPercent}

                  ></progress>{#if (downloadProgress?.stage === "download" || downloadProgress?.stage === "retry") && downloadProgress.total > 0}<small
                      >{(downloadProgress.bytes / 1048576).toFixed(1)} из {(
                        downloadProgress.total / 1048576
                      ).toFixed(1)} МБ</small
                    >{/if}
                </div>
                <button class="button secondary" onclick={cancelDownload}
                  >Отменить загрузку</button
                >
              </div>{/if}
            <details>
              <summary>Открыть локальный ZIP или папку</summary><label
                >Путь к ZIP или релизу<input
                  aria-label="Путь к релизу"
                  type="text"
                  bind:value={localPath}
                  disabled={busy || sessionStarting}
                  placeholder="/путь/payload_3.13.0.zip"
                /></label
              ><button
                class="button secondary"
                onclick={() => loadRelease()}
                disabled={busy || !localPath}>Открыть релиз</button
              >
            </details>
          </section>
        {:else if screen === 1}
          <div class="screen-heading">
            <span class="eyebrow">ПОДКЛЮЧЕНИЕ ПО USB</span>
            <h1>Подключите автомобиль</h1>
            <p class="subtitle">
              Включите отладку по USB в инженерном меню и подключите компьютер к
              головному устройству.
            </p>
          </div>
          <div class="connection-grid">
            <section
              class="status-panel"
              class:success={connected}
              class:warning={!connected}
            >
              <h2>
                {busy
                  ? "Проверяем подключение…"
                  : devices.length > 1
                    ? "Найдено несколько устройств"
                    : connected
                      ? "Автомобиль найден"
                      : devices[0]?.state === "unauthorized"
                        ? "Разрешите доступ на автомобиле"
                        : devices.length
                          ? "Автомобиль не отвечает"
                          : "Автомобиль не найден"}
              </h2>
              <p>
                {devices.length > 1
                  ? "Отключите другие Android-устройства и эмуляторы, затем нажмите «Обновить»."
                  : connected
                    ? "Проверьте сведения и подтвердите, что подключён нужный автомобиль."
                    : devices[0]?.state === "unauthorized"
                      ? "Подтвердите запрос «Разрешить отладку по USB» на экране автомобиля."
                      : "Проверьте USB-кабель и включите отладку по USB. В Windows может потребоваться драйвер, в Linux — разрешение доступа к USB."}
              </p>
              <div class="device-list">
                {#each devices as d}<div class="device">
                    <div>
                      <strong>{d.model || "Android-устройство"}</strong><code
                        >{d.serial}</code
                      >
                    </div>
                    <span class="device-status">{d.state}</span>
                  </div>{/each}
              </div>
              <button
                class="button secondary"
                onclick={refresh}
                disabled={busy || sessionStarting}>↻ Обновить</button
              >
              {#if connected}<label class="confirmation"
                  ><input
                    type="checkbox"
                    bind:checked={confirmed}
                    onchange={() =>
                      recordChoice("device-confirmation", {
                        confirmed,
                        serial: devices[0]?.serial,
                      })}
                    disabled={busy || sessionStarting}
                  />
                  Это мой автомобиль, подключённый для {action === "remove"
                    ? "удаления"
                    : "установки"} VoyahTune</label
                >{/if}
            </section>
            <aside class="code-panel" aria-label="Код инженерного меню">
              <h2>Инженерное меню</h2>
              <p class="code-label">Код для входа</p>
              <div class="code-line">
                <output class="engineering-code">{code || "—"}</output>
              </div>
              <p class="code-date">
                Дата расчёта: {date.split("-").reverse().join(".")} · Пекин
              </p>
              <p class="code-source">
                {manualDate
                  ? "Дата задана вручную."
                  : "По часам компьютера. Часы автомобиля пока не проверены."}
              </p>
              <label class="date-editor"
                >Изменить дату расчёта<input
                  type="date"
                  min="0001-01-01"
                  max="9999-12-31"
                  bind:value={date}
                  onchange={() => {
                    manualDate = true;
                    updateCode();
                  }}
                /></label
              >
              <p class="code-footnote">
                Если код не подходит, попробуйте увеличить число вручную:
                например, вместо 2921 введите 2922, или выберите следующий день
                в календаре. Возможна небольшая разница во времени; точный
                алгоритм смены кода в автомобиле неизвестен.
              </p>
            </aside>
          </div>
        {:else if screen === 2 && plan}
          <div class="screen-heading">
            <span class="eyebrow">ПРОВЕРКА ЗАВЕРШЕНА</span>
            <h1>{operationName}</h1>
            <p class="subtitle">
              Проверьте план. Изменение файлов начнётся после вашего
              подтверждения.
            </p>
          </div>
          <section class="plan-panel">
            <div class="plan-summary">
              <div>
                <h2>{plan.inventory.model}</h2>
                <p>
                  {plan.inventory.serial} · Android API {plan.inventory.sdk}
                </p>
              </div>
              <span class="badge"
                >{action === "remove" ? "Удаление" : "Установка"}</span
              >
            </div>
            <div class="plan-body">
              <p>
                <strong>Релиз:</strong>
                {releaseVersion || "Встроенные ресурсы удаления"}
              </p>
              {#if plan.inventory.state === "unchecked"}
                <p>
                  Выбранный релиз будет установлен поверх существующих файлов.
                </p>
              {:else}
                <p><strong>Сейчас в автомобиле:</strong> {inventoryName}</p>
                <details>
                  <summary>По каким признакам определено состояние</summary>
                  <p>
                    {action === "remove"
                      ? "Проверены наличие и пути приложений, системного Native и файлов VoyahTune. Подписи установленных APK при удалении не проверяются."
                      : "Проверены активные APK, системный Native, подписанные метаданные релиза, наличие загрузочных файлов и их SHA-256."}
                  </p>
                  <pre>{JSON.stringify(
                      {
                        packages: plan.inventory.packages,
                        files: plan.inventory.files,
                      },
                      null,
                      2,
                    )}</pre>
                </details>
              {/if}
              <ol class="plan-list">
                {#each operationProgress.stages as stage}<li>
                    {stage.title}
                  </li>{/each}
              </ol>
            </div>
          </section>
          {#each plan.warnings as warning}<p class="info-note">
              ⓘ {warning}
            </p>{/each}
          {#if action === "remove" && plan.cunbaRestorationAvailable}
            <section class="status-panel warning">
              <h2>Доступно восстановление Cunba</h2>
              <p>
                На ГУ найдены сохранённые данные Cunba. По вашему выбору после
                удаления VoyahTune установщик восстановит её файлы, автозапуск и
                прежнее состояние приложения, затем перезагрузит ГУ и проверит
                результат.
              </p>
              <label class="confirmation"
                ><input
                  type="checkbox"
                  bind:checked={restoreCunba}
                  onchange={() =>
                    recordChoice("cunba-restore-consent", {
                      approved: restoreCunba,
                    })}
                /> Восстановить Cunba после удаления VoyahTune</label
              >
              <p>
                Если не выбирать восстановление, Cunba останется отключённой.
              </p>
            </section>
          {/if}
          {#if action === "remove"}<label class="confirmation"
              ><input type="checkbox" bind:checked={removeConfirmed} /> Подтверждаю
              удаление обоих наборов VoyahTune, их настроек и данных</label
            >{/if}
        {:else if screen === 3 && plan}
          <div class="screen-heading">
            <span class="eyebrow"
              >{action === "remove" ? "УДАЛЕНИЕ" : "УСТАНОВКА"} VOYAHTUNE</span
            >
            <h1>
              {currentStage?.title || "Завершение операции"}
            </h1>
            <p class="subtitle">
              Не отключайте кабель и питание автомобиля. Здесь будет показан
              результат каждого этапа.
            </p>
          </div>
          {#if current === "verify" && readinessStatus}
            <ReadinessStatus {...readinessStatus} />
          {:else if current === "verify" && registrationStatus}
            <p class="info-note" role="status">{registrationStatus}</p>
          {/if}
          {#if current === "cunba-restore"}<p class="info-note">
              {cunbaProgress}
            </p>{/if}
          {#if canbusNotice}<section
              class="status-panel warning"
              role="alert"
              aria-label="Конфликт разрешения WRITE_CANBUS"
            >
              <h2>Нужно удалить конфликтующее приложение</h2>
              <p>{canbusNotice}</p>
              <div class="canbus-actions">
                <button
                  class="button danger"
                  disabled={canbusAnswerPending || stopRequested}
                  onclick={() => resolveCanbus(true)}
                  >Удалить приложение и продолжить</button
                ><button
                  class="button secondary"
                  disabled={canbusAnswerPending || stopRequested}
                  onclick={() => resolveCanbus(false)}
                  >Отменить установку</button
                >
              </div>
            </section>{/if}
          <div
            class="progress-track"
            role="progressbar"
            aria-label="Прогресс выполнения"
            aria-valuemin={0}
            aria-valuemax={100}
            aria-valuenow={operationProgress.percent}
          >
            <div
              class="progress-bar"
              style:width={`${operationProgress.percent}%`}
            ></div>
          </div>
          <p class="progress-text">
            Выполнено {operationProgress.percent}%
          </p>
          {#if current}
            <p class="current-operation" role="status">
              Сейчас: {plan.steps.find((step) => step.id === current)?.title ||
                current}
            </p>
          {/if}
          <ol class="step-list">
            {#each operationProgress.stages as stage, index}<li
                class="step-row"
                class:done={stage.completed}
                class:active={stage.active}
                aria-current={stage.active ? "step" : undefined}
              >
                <span class="step-indicator"
                  >{stage.completed ? "✓" : index + 1}</span
                ><span>{stage.title}</span>
              </li>{/each}
          </ol>
          {#if latestStepNotice}
            <p class="info-note" role="status">{latestStepNotice.message}</p>
          {/if}
          {#if stopRequested}<p class="info-note">
              Остановка запрошена. Текущий шаг завершится, затем операция
              остановится.
            </p>{/if}
        {:else if screen === 4}
          <div class="screen-heading">
            <span class="eyebrow"
              >{["success", "warning"].includes(outcome)
                ? "ГОТОВО"
                : "ОПЕРАЦИЯ ОСТАНОВЛЕНА"}</span
            >
            <h1>
              {finalTitle()}
            </h1>
            <p class="subtitle">
              {outcome === "warning"
                ? "Время ожидания подтверждения истекло."
                : outcome === "success"
                  ? action === "remove"
                    ? cunbaRestored
                      ? "VoyahTune удалён. Файлы и настройки Cunba восстановлены, загрузка Android проверена."
                      : "Команды удаления выполнены. Автомобиль перезагружается."
                    : "Запуск Native проверен после перезагрузки автомобиля."
                  : ["cancelled", "paused"].includes(outcome)
                    ? stopMessage
                    : error?.code === "READINESS_UNCONFIRMED"
                      ? "Можно повторить проверку без переустановки и перезагрузки автомобиля."
                      : "Завершённые шаги могли изменить автомобиль. После устранения причины выполните новую проверку."}
            </p>
          </div>
          {#if outcome === "warning"}
            <section class="status-panel warning" role="status">
              <h2>Не удалось проверить целостность установки</h2>
              <p>
                Установка завершилась, но проверить целостность установки не
                удалось. Проверьте самостоятельно, что всё работает. В случае
                проблем повторите установку.
              </p>
            </section>
          {/if}
          {#if outcome === "success"}<section class="status-panel success">
              <h2>
                {action === "remove"
                  ? "Приложения и компоненты удалены"
                  : "VoyahTune установлен"}
              </h2>
              <p>
                {action === "remove"
                  ? cunbaRestored
                    ? "Восстановлено прежнее состояние Cunba. Работу её функций проверьте на ГУ."
                    : "Резервные копии и журнал сохранены на компьютере."
                  : "Откройте VoyahTune на автомобиле, чтобы настроить доступные функции."}
              </p>
            </section>{/if}
        {/if}
        {#if closeNotice && busy}<p class="info-note" role="status">
            Сейчас выполняется проверка или установка. Дождитесь завершения;
            установку можно остановить кнопкой «Остановить после текущего шага».
          </p>{/if}
        {#if eventError}<section
            class="status-panel danger error-box"
            role="alert"
          >
            <h2>{eventError.message}</h2>
            <p>{eventError.nextAction}</p>
            <pre>{eventError.detail}</pre>
          </section>{/if}
        {#if cunbaChoice || cunbaRunning || cunbaReady}
          <section class="status-panel warning" role="status">
            <h2>
              {cunbaReady
                ? "Cunba отключена"
                : "Отключение Cunba перед установкой"}
            </h2>
            {#if cunbaRunning}
              <p>{cunbaProgress}</p>
              <p>
                Не отключайте USB и питание ГУ. Идёт отключение, перезагрузка
                или восстановление.
              </p>
            {:else if cunbaReady}
              <p>
                После перезагрузки активная Cunba не обнаружена. Android и
                лаунчер прошли проверку стабильности. Можно заново проверить
                автомобиль и продолжить установку.
              </p>
              <button
                class="button primary"
                disabled={busy || sessionStarting}
                onclick={continueAfterCunba}
                >Продолжить установку VoyahTune</button
              >
            {:else}
              <p>
                Можно остановить установку или отключить поддерживаемые
                компоненты Cunba. Её функции станут недоступны. Исходные файлы и
                настройки будут сохранены.
              </p>
              <p>
                ГУ перезагрузится. Если Cunba останется активной, изменения
                будут восстановлены, а установка заблокирована. Неизвестные
                компоненты автоматически не изменяются.
              </p>
              <label
                ><input
                  type="checkbox"
                  bind:checked={cunbaConfirmed}
                  onchange={() =>
                    recordChoice("cunba-disable-consent", {
                      approved: cunbaConfirmed,
                    })}
                  disabled={busy || sessionStarting}
                /> Согласен на отключение Cunba и перезагрузку ГУ</label
              >
              <button
                class="button secondary"
                disabled={busy || sessionStarting}
                onclick={stopCunbaInstallation}>Остановить установку</button
              >
              <button
                class="button primary"
                disabled={busy || !cunbaConfirmed || !connected}
                onclick={disableCunba}
                >{error?.code === "CUNBA_ROLLBACK_REQUIRED"
                  ? "Повторить восстановление"
                  : "Отключить Cunba"}</button
              >
            {/if}
          </section>
        {/if}
        {#if voyahTweaksChoice || voyahTweaksRunning || voyahTweaksReady}
          <section class="status-panel warning" role="status">
            <h2>
              {voyahTweaksReady
                ? "VoyahTweaks отключён"
                : "Найдены признаки VoyahTweaks"}
            </h2>
            {#if voyahTweaksRunning}
              <p>{voyahTweaksProgress}</p>
              <p>
                Не отключайте USB и питание ГУ. Идёт отключение, перезагрузка
                или восстановление.
              </p>
            {:else if voyahTweaksReady}
              <p>
                После перезагрузки активный VoyahTweaks не обнаружен. Android и
                лаунчер прошли проверку стабильности. Можно заново проверить
                автомобиль и продолжить установку.
              </p>
              <button
                class="button primary"
                disabled={busy || sessionStarting}
                onclick={continueAfterVoyahTweaks}
                >Продолжить установку VoyahTune</button
              >
            {:else}
              <p>
                Можно остановить установку или отключить поддерживаемые
                компоненты VoyahTweaks. Его функции станут недоступны. Исходные
                файлы и настройки будут сохранены.
              </p>
              <p>
                ГУ перезагрузится. Если VoyahTweaks останется активным,
                изменения будут восстановлены, а установка заблокирована.
                Неизвестные компоненты автоматически не изменяются.
              </p>
              <label
                ><input
                  type="checkbox"
                  bind:checked={voyahTweaksConfirmed}
                  onchange={() =>
                    recordChoice("voyahtweaks-disable-consent", {
                      approved: voyahTweaksConfirmed,
                    })}
                  disabled={busy || sessionStarting}
                /> Согласен на отключение VoyahTweaks и перезагрузку ГУ</label
              >
              <button
                class="button secondary"
                disabled={busy || sessionStarting}
                onclick={stopVoyahTweaksInstallation}
                >Остановить установку</button
              >
              <button
                class="button primary"
                disabled={busy || !voyahTweaksConfirmed || !connected}
                onclick={disableVoyahTweaks}
                >{error?.code === "VOYAHTWEAKS_ROLLBACK_REQUIRED"
                  ? "Повторить восстановление"
                  : "Отключить VoyahTweaks"}</button
              >
            {/if}
          </section>
        {/if}
        {#if error}<section class="status-panel danger error-box" role="alert">
            <h2>{error.message}</h2>
            {#if screen === 4 && current}<p>
                <strong
                  >{error.code === "CANCELLED"
                    ? "Последний шаг"
                    : "Ошибка на шаге"}:</strong
                >
                {plan?.steps.find((s) => s.id === current)?.title || current}
              </p>{/if}
            <p>{error.nextAction}</p>
            <details open={screen === 4}>
              <summary>Технические подробности · {error.code}</summary>
              <pre>{error.detail}</pre>
            </details>
          </section>{/if}
        {#if reportPath}<p class="report-path">Отчёт: {reportPath}</p>{/if}
      </div>
      <footer class="footer">
        {#if screen === 0}
          <div class="operation-controls">
            <fieldset class="mode-picker">
              <legend>Операция</legend>
              <div class="mode-selectors">
                {#each operations as operation}
                  <label
                    class="mode-selector"
                    class:selected={action === operation.id}
                    class:danger={operation.id === "remove"}
                  >
                    <input
                      type="radio"
                      name="action"
                      value={operation.id}
                      checked={action === operation.id}
                      disabled={busy || sessionStarting}
                      onchange={() => choose(operation.id)}
                    />
                    <span>
                      <strong>{operation.name}</strong>
                      <small>{operation.subtitle}</small>
                    </span>
                  </label>
                {/each}
              </div>
            </fieldset>
            {#if action}
              <p class="mode-description">
                {operations.find((operation) => operation.id === action)
                  ?.details}
              </p>
            {/if}
            <span class="footer-note next-reason" id="next-reason" role="status"
              >{nextBlocked ||
                "На следующем шаге проверим подключение автомобиля"}</span
            >
          </div>
        {/if}
        {#if screen === 2 && plan && action !== "remove"}
          <div class="installation-options">
            <fieldset class="dns-box" disabled={busy || sessionStarting}>
              <legend>Яндекс DNS</legend>
              <p>
                Эта настройка позволяет иметь доступ к сервисам, которые доступны
                в белых списках.
              </p>
              <div class="dns-options">
                {#each [{ id: "keep", label: "Оставить как есть" }, { id: "on", label: "Включить" }, { id: "off", label: "Выключить" }] as option}
                  <label>
                    <input
                      type="radio"
                      name="dns"
                      value={option.id}
                      bind:group={dns}
                      onchange={() =>
                        recordChoice("dns-selected", { dns }, undefined, dns)}
                    />
                    {option.label}
                  </label>
                {/each}
              </div>
            </fieldset>
            <fieldset class="dns-box" disabled={busy || sessionStarting}>
              <legend>Звук поворотников</legend>
              <div class="dns-options">
                {#each [{ restore: true, label: "Восстановить оригинальный звук" }, { restore: false, label: "Оставить как есть" }] as option}
                  <label>
                    <input
                      type="radio"
                      name="turn-sound"
                      checked={plan.request.restoreTurnSound === option.restore}
                      onchange={() => selectTurnSound(option.restore)}
                    />
                    {option.label}
                  </label>
                {/each}
              </div>
            </fieldset>
            {#if plan.oemOptionsAvailable}
              <fieldset class="vehicle-option" disabled={busy || sessionStarting}>
                <legend>Fake аккаунт</legend>
                <label class="option-checkbox">
                  <input
                    type="checkbox"
                    checked={plan.request.options.fakeAccount}
                    onchange={(event) =>
                      selectInstallOption("fakeAccount", event.currentTarget)}
                  />
                  <strong>Включение Fake аккаунта</strong>
                </label>
                <p>Активация сохранения режимов езды штатными средствами.</p>
                <p class="account-warning">
                  Если у вас уже есть мастер аккаунт или расширенный гостевой
                  аккаунт — не применяйте Fake аккаунт.
                </p>
              </fieldset>
              <fieldset class="vehicle-option" disabled={busy || sessionStarting}>
                <legend>Китайская навигация</legend>
                <label class="option-checkbox">
                  <input
                    type="checkbox"
                    checked={plan.request.options.disableChineseNavigation}
                    onchange={(event) =>
                      selectInstallOption("disableChineseNavigation", event.currentTarget)}
                  />
                  <strong>Отключить китайскую навигацию</strong>
                </label>
                <p>Отключение dueros во время подготовки автомобиля.</p>
                <p>
                  Резервная копия остаётся на автомобиле:
                  <code>/sdcard/dueros</code>.
                </p>
              </fieldset>
            {/if}
          </div>
        {/if}
        <div class="footer-toolbar">
          {@render logActions()}
          <div class="navigation-actions">
            {#if cunbaRunning || cunbaReady || cunbaChoice}
              <span class="footer-note">
                {cunbaRunning
                  ? "Дождитесь завершения операции"
                  : "Выберите действие в разделе Cunba"}
              </span>
            {:else if screen === 0}
              <button
                class="button primary"
                disabled={!!nextBlocked}
                aria-describedby="next-reason"
                onclick={next}>Далее</button
              >
            {:else if screen === 1}
              <button
                class="button secondary"
                disabled={busy || sessionStarting}
                onclick={() => {
                  screen = 0;
                  error = null;
                }}>Назад</button
              >
              <button
                class="button primary"
                disabled={busy || !connected || !confirmed}
                onclick={() => review()}
                >{busy ? "Проверяем…" : "Проверить автомобиль"}</button
              >
            {:else if screen === 2}
              <button
                class="button secondary"
                onclick={() => {
                  screen = 1;
                  confirmed = false;
                }}>Назад</button
              >
              <button
                class="button"
                class:primary={action !== "remove"}
                class:danger={action === "remove"}
                disabled={busy ||
                  sessionStarting ||
                  !eventsReady ||
                  (action === "remove" && !removeConfirmed)}
                onclick={() => start()}
                >{action === "remove"
                  ? "Удалить VoyahTune"
                  : "Начать установку"}</button
              >
            {:else if screen === 3}
              <button class="button secondary" onclick={() => (logOpen = true)}
                >Журнал</button
              >
              <button
                class="button secondary"
                disabled={stopRequested}
                onclick={stop}>Остановить после текущего шага</button
              >
            {:else}
              <div class="footer-actions">
                <button
                  class="button secondary"
                  onclick={() => (logOpen = true)}>Журнал</button
                >
                <button class="button secondary" onclick={saveReport}
                  >Сохранить отчёт</button
                >
              </div>
              <button
                class="button primary"
                disabled={sessionStarting}
                onclick={["success", "warning"].includes(outcome)
                  ? () => {
                      screen = 0;
                      action = null;
                      error = null;
                    }
                  : retry}
                >{outcome === "warning"
                  ? "Завершить"
                  : outcome === "success"
                    ? "В начало"
                    : verificationPending
                      ? "Повторить проверку"
                      : "Проверить заново"}</button
              >
            {/if}
          </div>
        </div>
      </footer>
    </main>
  </div>
</div>
{#if logOpen}<dialog
    use:showLog
    onclose={() => (logOpen = false)}
    class="log-modal"
    aria-label="Журнал операции"
  >
    <header>
      <h2>Журнал операции</h2>
      <button class="button secondary" onclick={() => (logOpen = false)}
        >Закрыть</button
      >
    </header>
    <p>
      Последние события. Полный журнал автоматически сохраняется на компьютере.
    </p>
    <pre>{events
        .map(
          (e) =>
            `${e.timestamp} [${e.stepId || e.type}] ${e.message}${e.data.script ? "\n" + e.data.script : ""}`,
        )
        .join("\n") ||
        (screen === 4
          ? "События не получены. Ошибка выше содержит подробности; сохраните отчёт."
          : "Операция ещё не запускалась.")}</pre>
    <div class="footer-actions">
      <button class="button primary" onclick={saveReport}
        >Сохранить отчёт</button
      >
      {@render logActions()}
    </div>
  </dialog>{/if}
</svelte:boundary>

<style>
  .footer {
    flex-direction: column;
    align-items: stretch;
    gap: 12px;
  }
  .operation-controls .mode-picker {
    margin: 0;
  }
  .operation-controls .mode-description {
    margin-top: 10px;
  }
  .operation-controls .next-reason {
    display: block;
    margin-top: 10px;
  }
  .installation-options {
    display: grid;
    grid-template-columns: repeat(auto-fit, minmax(240px, 1fr));
    gap: 12px;
  }
  .installation-options fieldset {
    margin: 0;
    padding: 12px 16px;
    min-width: 0;
    border: 1px solid var(--line);
    border-radius: 12px;
  }
  .vehicle-option p {
    margin: 10px 0 0;
    line-height: 1.4;
    font-size: 13px;
  }
  .option-checkbox {
    display: flex;
    align-items: flex-start;
    gap: 8px;
  }
  .option-checkbox input {
    flex-shrink: 0;
    margin-top: 3px;
  }
  .account-warning {
    color: var(--amber);
  }
  .current-operation {
    margin-top: 12px;
    font-size: 13px;
    color: var(--muted);
  }
  .footer-toolbar {
    display: flex;
    align-items: flex-start;
    justify-content: space-between;
    flex-wrap: wrap;
    gap: 12px 18px;
  }
  .navigation-actions {
    display: flex;
    align-items: center;
    justify-content: flex-end;
    flex-wrap: wrap;
    gap: 10px;
    margin-left: auto;
  }
  .log-actions {
    min-width: 0;
  }
  .log-upload-progress {
    width: 360px;
    max-width: 100%;
    margin-top: 12px;
  }
  .log-upload-progress progress {
    display: block;
    width: 100%;
    height: 8px;
    accent-color: var(--teal);
  }
  .catalog-actions {
    display: flex;
    align-items: center;
    gap: 10px;
  }
</style>
