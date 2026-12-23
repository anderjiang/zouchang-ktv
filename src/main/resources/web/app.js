(() => {
  'use strict';
  const $ = (id) => document.getElementById(id);
  const SONG_PAGE_SIZE = 30;
  const ARTIST_PAGE_SIZE = 200;

  const memoryStorage = Object.create(null);
  function storageGet(key) {
    try { return localStorage.getItem(key) || ''; } catch (_) { return memoryStorage[key] || ''; }
  }
  function storageSet(key, val) {
    memoryStorage[key] = String(val);
    try { localStorage.setItem(key, String(val)); } catch (_) {}
  }
  function storageRemove(key) {
    delete memoryStorage[key];
    try { localStorage.removeItem(key); } catch (_) {}
  }

  function appendOrReplaceHtml(el, html, reset) {
    if (!el) return;
    if (reset) {
      el.innerHTML = html;
    } else if (html) {
      el.insertAdjacentHTML('beforeend', html);
    }
  }

  let token = storageGet('ktv_token');
  let requesterName = storageGet('ktv_requester').trim().slice(0, 24);
  let requesterOpen = false;
  let ws = null;
  let reconnectTimer = 0;
  let wsHeartbeatTimer = 0;
  let wsLastActivityAt = 0;
  let wsRetryCount = 0;
  let pinRequired = false;
  let pinSubmitting = false;
  let activeTab = 'search';
  let latestState = {};
  let latestQueue = [];
  let queuePositionMap = new Map();
  let seekDragging = false;
  let seekArmedByUser = false;
  let volumeDragging = false;
  let volumeBeforeMute = 80;
  let shareQrObjectUrl = null;
  let shareUrlText = location.origin;
  let dpadOpen = false;

  // 清空待播原地兩段式確認狀態
  let clearQueueArmed = false;
  let clearQueueArmTimer = 0;
  let activeQueueKeyEntryId = null;
  let activeQueueKeySongId = null;
  let activeQueueKeySongTitle = '';
  let activeQueueKeyValue = 0;
  let activeQueueKeyRemembered = null;

  // 搜尋與篩選狀態（以單點 Chip 取代原生下拉選單，並支援本機／YouTube 切換）
  let searchSource = 'local';
  let searchPage = 0;
  let searchSeq = 0;
  let searchTimer = 0;
  let searchLoading = false;
  let filtersOpen = false;
  let filterLanguage = '';
  let filterSingerType = '';
  let filterWordCount = '';
  let availableLanguages = [];
  let availableWordCounts = [];
  let allArtistsCache = [];
  let preloadSeq = 0;

  // YouTube 搜尋狀態
  let ytSeq = 0;
  let ytLoading = false;
  let ytNextPage = null;
  let ytLastQuery = '';
  const ytItemCache = new Map();

  // 歌手瀏覽狀態（不限前 500 位，支援跨頁全量搜尋）
  let artistType = '';
  let artistNextPage = 0;
  let artistHasMore = true;
  let artistItems = [];
  let artistLoading = false;
  let artistSeq = 0;
  let artistSearchTimer = 0;
  let selectedArtist = null;
  let artistSongsPage = 0;
  let artistSongsSeq = 0;
  let artistSongsTimer = 0;
  let artistSongsLoading = false;

  // 排行 / 收藏狀態
  let chartMode = 'popular';
  let chartPage = 0;
  let chartSeq = 0;
  let chartsLoading = false;
  let favPage = 0;
  let favSeq = 0;
  let favLoading = false;
  let favoriteLists = [];
  let selectedFavListId = '';
  const songFavoriteListsMap = new Map();
  const songTitleCache = new Map();
  let favPickerSongId = null;
  let favPickerSelected = new Set();
  let favManageEditingId = null;
  let favDeleteArmedId = null;
  let favDeleteArmTimer = 0;
  const FAV_PRESET_NAMES = ['姐姐', '妹妹', '哥哥', '弟弟', '爸爸', '媽媽'];

  const authHeaders = () => (token ? { Authorization: `Bearer ${token}` } : {});

  function esc(value) {
    return String(value ?? '').replace(/[&<>"']/g, (c) => (
      { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]
    ));
  }

  function haptic(ms = 12) {
    try {
      if (navigator.vibrate) navigator.vibrate(ms);
    } catch (_) {}
  }

  function toast(message, options = {}) {
    const { actionLabel, onAction, duration = 2400 } = options;
    const el = $('toast');
    el.innerHTML = '';
    const msgSpan = document.createElement('span');
    msgSpan.textContent = message;
    el.appendChild(msgSpan);
    if (actionLabel && typeof onAction === 'function') {
      const btn = document.createElement('button');
      btn.type = 'button';
      btn.className = 'toast-action';
      btn.textContent = actionLabel;
      btn.addEventListener('click', () => {
        clearTimeout(toast._t);
        el.classList.remove('show');
        onAction();
      });
      el.appendChild(btn);
    }
    el.classList.add('show');
    clearTimeout(toast._t);
    toast._t = setTimeout(() => el.classList.remove('show'), duration);
  }

  function setConnStatus(text, cls) {
    const el = $('connection');
    el.textContent = text;
    el.className = cls;
  }

  function showOffline(show) {
    $('offlineBanner').classList.toggle('hidden', !show);
  }

  function showPin() {
    const needsPin = pinRequired && !token;
    $('pinPanel').classList.toggle('hidden', !needsPin);
    if (needsPin) {
      setTimeout(() => { try { $('pin').focus(); } catch (_) {} }, 50);
    }
  }

  async function api(path, options = {}) {
    let response;
    try {
      response = await fetch(path, {
        ...options,
        headers: {
          ...authHeaders(),
          ...(options.body ? { 'Content-Type': 'application/json' } : {}),
          ...(options.headers || {})
        }
      });
    } catch (_) {
      showOffline(true);
      setConnStatus('伺服器離線 · 無法連線', 'conn-err');
      throw new Error('無法連線到 走唱 主機');
    }
    showOffline(false);
    const text = await response.text();
    let value = {};
    if (text) {
      try { value = JSON.parse(text); } catch (_) { value = { error: text }; }
    }
    if (response.status === 401) {
      if (path === '/api/v1/auth') {
        throw new Error(value.error || 'PIN 錯誤');
      }
      token = '';
      storageRemove('ktv_token');
      clearTimeout(reconnectTimer);
      if (ws) {
        const staleWs = ws;
        ws = null;
        try { staleWs.close(); } catch (_) {}
      }
      pinRequired = true;
      showPin();
      setConnStatus('需要 PIN 驗證', 'conn-warn');
      throw new Error(value.error || '驗證已失效，請輸入 PIN');
    }
    if (!response.ok) throw new Error(value.error || '要求失敗');
    return value;
  }

  async function login() {
    if (pinSubmitting) return;
    const rawPin = $('pin').value.trim();
    if (!rawPin) {
      $('pinError').textContent = '請輸入 4 位數字 PIN';
      return;
    }
    pinSubmitting = true;
    $('login').disabled = true;
    try {
      const result = await api('/api/v1/auth', {
        method: 'POST',
        body: JSON.stringify({ pin: rawPin })
      });
      token = result.token;
      storageSet('ktv_token', token);
      $('pinError').textContent = '';
      $('pin').value = '';
      $('pin').blur();
      showPin();
      connectSocket();
      await refreshAll(true);
      toast('包廂驗證成功，已連線');
    } catch (e) {
      $('pinError').textContent = e.message;
      $('pin').value = '';
      try { $('pin').focus(); } catch (_) {}
    } finally {
      pinSubmitting = false;
      $('login').disabled = false;
    }
  }

  function stopWsHeartbeat() {
    clearInterval(wsHeartbeatTimer);
    wsHeartbeatTimer = 0;
  }

  function startWsHeartbeat() {
    stopWsHeartbeat();
    wsHeartbeatTimer = setInterval(() => {
      if (!ws) return;
      if (Date.now() - wsLastActivityAt > 50_000) {
        try { ws.close(); } catch (_) {}
        return;
      }
      if (ws.readyState === WebSocket.OPEN) {
        try { ws.send(JSON.stringify({ type: 'ping' })); } catch (_) {}
      }
    }, 20_000);
  }

  let hasConnectedSocketOnce = false;

  function connectSocket() {
    clearTimeout(reconnectTimer);
    stopWsHeartbeat();
    if (ws) {
      ws.onopen = null;
      ws.onclose = null;
      ws.onerror = null;
      ws.onmessage = null;
      try { ws.close(); } catch (_) {}
      ws = null;
    }
    const scheme = location.protocol === 'https:' ? 'wss:' : 'ws:';
    const socket = new WebSocket(`${scheme}//${location.host}/ws/v1?token=${encodeURIComponent(token)}`);
    ws = socket;
    socket.onopen = () => {
      if (ws !== socket) return;
      const isReconnect = hasConnectedSocketOnce;
      hasConnectedSocketOnce = true;
      wsRetryCount = 0;
      wsLastActivityAt = Date.now();
      showOffline(false);
      setConnStatus('已連線 · 即時同步', 'conn-ok');
      startWsHeartbeat();
      if (isReconnect) {
        refreshQueue().catch(() => {});
      }
    };
    socket.onclose = (ev) => {
      if (ws !== socket) return;
      stopWsHeartbeat();
      if (ev.code === 1008) {
        token = '';
        storageRemove('ktv_token');
        pinRequired = true;
        showPin();
        setConnStatus('驗證失效 · 請輸入 PIN', 'conn-warn');
        return;
      }
      wsRetryCount += 1;
      const delays = [800, 1500, 2500, 4000];
      const delayMs = delays[Math.min(wsRetryCount - 1, delays.length - 1)];
      setConnStatus(wsRetryCount === 1 ? '重新連線中…' : '連線中斷 · 正在重試…', 'conn-warn');
      if (wsRetryCount >= 2) showOffline(true);
      reconnectTimer = setTimeout(connectSocket, delayMs);
    };
    socket.onerror = () => {
      if (ws !== socket) return;
      if (socket.readyState === WebSocket.OPEN || socket.readyState === WebSocket.CONNECTING) {
        try { socket.close(); } catch (_) {}
      }
    };
    socket.onmessage = (event) => {
      if (ws !== socket) return;
      wsLastActivityAt = Date.now();
      try {
        const msg = JSON.parse(event.data);
        if (msg.type === 'pong') return;
        if (msg.type.startsWith('player.') || msg.type === 'state.snapshot') renderState(msg.data);
        if (msg.type === 'queue.changed') renderQueue(msg.data);
        if (msg.type === 'favorites.changed') {
          loadFavoriteLists().then(() => {
            if (activeTab === 'favorites') loadFavorites(true);
            else if (activeTab === 'search' && searchSource === 'local') loadSearch(true);
            else if (activeTab === 'artists' && selectedArtist) loadArtistSongs(true);
            else if (activeTab === 'charts') loadCharts(true);
            if (!$('favManageSheet').classList.contains('hidden')) renderFavManageSheet();
            if (!$('favPickerSheet').classList.contains('hidden')) renderFavPickerList();
          }).catch(() => {});
        }
        if (msg.type === 'error' && msg.data?.message) toast(msg.data.message);
      } catch (_) {}
    };
  }

  function fmtTime(ms) {
    const sec = Math.max(0, Math.floor((ms || 0) / 1000));
    const m = String(Math.floor(sec / 60)).padStart(2, '0');
    const s = String(sec % 60).padStart(2, '0');
    return `${m}:${s}`;
  }

  function renderPitchMeter(keyVal) {
    const cells = [];
    for (let k = -6; k <= 6; k++) {
      const cls = ['pitch-cell'];
      if (k === 0) cls.push('center');
      if (k === keyVal) {
        cls.push('current');
      } else if (keyVal > 0 && k > 0 && k < keyVal) {
        cls.push('filled-pos');
      } else if (keyVal < 0 && k < 0 && k > keyVal) {
        cls.push('filled-neg');
      }
      cells.push(`<span class="${cls.join(' ')}"></span>`);
    }
    $('pitchMeter').innerHTML = cells.join('');
  }

  function setStatusPill(el, text, toneClass) {
    el.textContent = text;
    el.className = `status-pill ${toneClass}`;
  }

  function setStateTag(el, text, toneClass) {
    el.textContent = text;
    el.className = `state-tag ${toneClass}`;
  }

  function renderState(s = {}) {
    const prevTrackId = latestState.currentTrack?.id || null;
    latestState = s;
    const track = s.currentTrack;
    const title = track?.title || '待機中';
    const artistPart = (track?.artists && track.artists.length) ? `${track.artists.join('、')} · ` : '';
    const statusText = s.errorMessage
      ? `播放錯誤：${s.errorMessage}`
      : !track
        ? '請點選上方歌曲加入待播'
        : s.isPlaying
          ? (s.publicPlayback ? '公播中' : '播放中')
          : s.playbackState === 'BUFFERING'
            ? '載入中'
            : (s.publicPlayback ? '公播暫停' : '已暫停');

    const dur = Math.max(0, Number(s.durationMs || 0));
    const pos = Math.min(dur || Infinity, Math.max(0, Number(s.positionMs || 0)));
    const timePart = track && dur > 0 ? ` · ${fmtTime(pos)}/${fmtTime(dur)}` : '';
    const pct = dur > 0 ? Math.min(100, Math.max(0, (pos / dur) * 100)) : 0;

    // 底部拇指快控列同步
    $('topNowTitle').textContent = track?.isYouTube ? `[YT] ${title}` : title;
    $('topNowMeta').textContent = `${artistPart}${statusText}${timePart}`;
    $('nowPulse').classList.toggle('idle', !track || !s.isPlaying);
    $('topToggleBtn').textContent = s.isPlaying ? '❚❚' : '▶';
    $('dockProgressFill').style.width = `${pct.toFixed(1)}%`;

    const vocalSupported = s.vocalSwitchSupported !== false;
    const isOriginal = vocalSupported && s.vocalMode === 'ORIGINAL';
    const keyVal = Number(s.keySemitones || 0);
    const isLoop = s.playbackMode === 'LOOP_SINGLE';
    const chMode = s.channelMode || 'NORMAL';
    const hasSidecar = !!s.hasSidecarAudio;
    const isMultiTrack = Number(s.audioTrackCount || 0) >= 2;
    const canSwitchSongChannel = !!track && !hasSidecar && !isMultiTrack && vocalSupported;
    const trackChMap = (!s.trackChannelMap || s.trackChannelMap === 'DEFAULT')
      ? 'LEFT_VOCAL_RIGHT_ORIGINAL'
      : s.trackChannelMap;
    const isStereoCancelTrack = !hasSidecar && !isMultiTrack && trackChMap === 'STEREO_VOCAL_CANCEL';
    const maxVol = s.maxAppVolume ?? 100;
    const appVol = s.appVolume ?? 100;
    if (appVol > 0) volumeBeforeMute = appVol;
    const isMuted = appVol === 0;

    // 拇指熱區 1 鍵原／伴唱切換鈕（免開抽屜直接切換＋高對比狀態色）
    const dockVocalBtn = $('dockVocalBtn');
    dockVocalBtn.disabled = !vocalSupported;
    dockVocalBtn.textContent = !vocalSupported
      ? '🚫 單聲'
      : (isOriginal ? '🎙 原唱' : (isStereoCancelTrack && chMode === 'NORMAL' ? '🎤 消人聲' : '🎤 伴唱'));
    dockVocalBtn.className = `mini-ctrl vocal-ctrl ${!vocalSupported ? 'mode-mono' : (isOriginal ? 'mode-orig' : 'mode-acc')}`;

    // 非預設進階設定提醒（免開抽屜一眼知道調性／循環／靜音／聲道被改過）
    const modParts = [];
    if (keyVal !== 0) modParts.push(`${keyVal > 0 ? '+' : ''}${keyVal}調`);
    if (isLoop) modParts.push('循環');
    if (isStereoCancelTrack) modParts.push('立體聲');
    else if (canSwitchSongChannel && trackChMap === 'LEFT_ORIGINAL_RIGHT_VOCAL') modParts.push('左原右伴');
    else if (chMode === 'FLIPPED') modParts.push('反轉');
    else if (chMode === 'STEREO') modParts.push('立體');
    else if (chMode === 'VOCAL_CANCEL') modParts.push('消人聲');
    if (isMuted) modParts.push('靜音');
    const hasResettableSettings = keyVal !== 0 || isLoop || chMode !== 'NORMAL' || isMuted;
    const hasModifiedSettings = modParts.length > 0;
    $('dockModBadges').textContent = modParts.join(' · ');
    $('dockModBadges').classList.toggle('hidden', !hasModifiedSettings);
    $('remoteModifiedDot').classList.toggle('hidden', !hasModifiedSettings);

    // 遙控抽屜同步
    $('remoteSheetTitle').textContent = track?.isYouTube ? `[YT] ${title}` : title;
    $('nowMeta').textContent = `${artistPart}${statusText}`;
    $('remoteToggleBtn').textContent = s.isPlaying ? '❚❚ 暫停' : '▶ 播放';
    $('resetAllRemoteBtn').classList.toggle('hidden', !hasResettableSettings);

    // 頂部可點擊狀態總覽列（視覺分級：預設態低調灰藍 vs 變更態高對比高亮）
    setStatusPill(
      $('modeDisplay'),
      !vocalSupported ? '單聲道' : (isOriginal ? '● 原唱' : (isStereoCancelTrack && chMode === 'NORMAL' ? '● 消人聲伴唱' : '● 伴唱')),
      !vocalSupported ? 'st-default' : (isOriginal ? 'st-warn' : 'st-ok')
    );
    $('modeDisplay').disabled = !vocalSupported;

    const keyLabel = keyVal === 0 ? '原調' : `● ${keyVal > 0 ? '+' : ''}${keyVal} 調 ↺`;
    setStatusPill($('keyDisplay'), keyLabel, keyVal === 0 ? 'st-default' : 'st-warn');

    setStatusPill(
      $('playModeDisplay'),
      isLoop ? '● 單曲循環' : '順序播放',
      isLoop ? 'st-active' : 'st-default'
    );

    const songChLabels = {
      LEFT_VOCAL_RIGHT_ORIGINAL: '左伴右原',
      LEFT_ORIGINAL_RIGHT_VOCAL: '左原右伴',
      STEREO_VOCAL_CANCEL: '立體聲'
    };
    const chLabel = !track
      ? '聲道'
      : hasSidecar
        ? '外掛伴唱'
        : isMultiTrack
          ? '雙音軌'
          : !vocalSupported
            ? '單聲道'
            : (songChLabels[trackChMap] || '左伴右原');
    setStatusPill(
      $('channelDisplay'),
      isStereoCancelTrack ? `● 🎧 ${chLabel}` : (canSwitchSongChannel && trackChMap === 'LEFT_ORIGINAL_RIGHT_VOCAL' ? `● ${chLabel}` : chLabel),
      isStereoCancelTrack ? 'st-active' : (canSwitchSongChannel && trackChMap === 'LEFT_ORIGINAL_RIGHT_VOCAL' ? 'st-warn' : 'st-default')
    );
    $('channelDisplay').disabled = !canSwitchSongChannel;

    const volPillText = isMuted
      ? '● 已靜音'
      : (maxVol < 100 ? `音量 ${appVol}% (上限${maxVol})` : `音量 ${appVol}%`);
    setStatusPill(
      $('volumeDisplay'),
      volPillText,
      isMuted ? 'st-danger' : 'st-default'
    );

    // 人聲模式雙態分段開關
    setStateTag(
      $('vocalStateBadge'),
      !vocalSupported
        ? '單聲道不支援'
        : isStereoCancelTrack && chMode === 'NORMAL'
          ? (isOriginal ? '● 立體聲原唱' : '● 消人聲伴唱')
          : (isOriginal ? '● 原唱中' : '● 伴唱中'),
      !vocalSupported ? 'st-default' : (isOriginal ? 'st-warn' : 'st-ok')
    );
    $('vocalAccBtn').disabled = !vocalSupported;
    $('vocalOrigBtn').disabled = !vocalSupported;
    $('vocalAccBtn').className = `rm-seg-btn ${vocalSupported && !isOriginal ? 'active-ok' : ''}`;
    $('vocalOrigBtn').className = `rm-seg-btn ${isOriginal ? 'active-warn' : ''}`;
    const accLabel = isStereoCancelTrack && chMode === 'NORMAL' ? '🎤 消人聲伴唱' : '🎤 伴唱';
    const origLabel = isStereoCancelTrack && chMode === 'NORMAL' ? '🎙 立體聲原唱' : '🎙 原唱';
    $('vocalAccBtn').textContent = vocalSupported && !isOriginal ? `✓ ${accLabel}` : accLabel;
    $('vocalOrigBtn').textContent = isOriginal ? `✓ ${origLabel}` : origLabel;

    // 播放模式雙態分段開關
    setStateTag(
      $('playModeStateBadge'),
      isLoop ? '● 單曲循環' : '順序播放',
      isLoop ? 'st-active' : 'st-default'
    );
    $('modeSeqBtn').className = `rm-seg-btn ${!isLoop ? 'active' : ''}`;
    $('modeLoopBtn').className = `rm-seg-btn ${isLoop ? 'active' : ''}`;
    $('modeSeqBtn').textContent = !isLoop ? '✓ 順序播放' : '➡ 順序播放';
    $('modeLoopBtn').textContent = isLoop ? '✓ 單曲循環' : '🔁 單曲循環';

    // 升降調與音階視覺條
    setStateTag(
      $('keyPitchLabel'),
      keyVal === 0 ? '原調 (0)' : (keyVal > 0 ? `升 ${keyVal} 調 (+${keyVal})` : `降 ${-keyVal} 調 (${keyVal})`),
      keyVal === 0 ? 'st-default' : 'st-warn'
    );
    $('keyResetInlineBtn').classList.toggle('hidden', keyVal === 0);
    renderPitchMeter(keyVal);
    document.querySelectorAll('[data-key-preset]').forEach((b) => {
      const preset = Number(b.dataset.keyPreset);
      const isActive = preset === keyVal;
      b.classList.toggle('active', isActive);
      const baseText = preset === -3 ? '男調 -3' : (preset === 0 ? '原調 0' : '女調 +3');
      b.textContent = isActive ? `✓ ${baseText}` : baseText;
    });
    const canRememberCur = !!track && !latestState.publicPlayback;
    $('remoteKeyMemRow').classList.toggle('hidden', !canRememberCur);
    if (canRememberCur) {
      const mem = track.preferredKeySemitones;
      const hasMem = mem !== null && mem !== undefined;
      $('remoteKeyMemLabel').textContent = hasMem ? `已記憶：${formatKeyValueLabel(mem)}` : '尚未記憶此歌調性';
      $('remoteKeyMemLabel').classList.toggle('saved', hasMem);
      $('remoteKeyClearBtn').classList.toggle('hidden', !hasMem);
    }

    // 歌曲聲道類型（三態一鍵切換：左伴右原 / 左原右伴 / 立體聲）
    setStateTag(
      $('channelStateBadge'),
      chLabel,
      isStereoCancelTrack ? 'st-active' : (canSwitchSongChannel && trackChMap === 'LEFT_ORIGINAL_RIGHT_VOCAL' ? 'st-warn' : 'st-default')
    );
    document.querySelectorAll('[data-song-ch-key]').forEach((b) => {
      const key = b.dataset.songChKey;
      const active = canSwitchSongChannel && key === trackChMap;
      b.disabled = !canSwitchSongChannel;
      b.classList.toggle('active', active);
      const baseText = key === 'STEREO_VOCAL_CANCEL' ? '🎧 立體聲' : (songChLabels[key] || key);
      b.textContent = active ? `✓ ${baseText}` : baseText;
    });
    $('channelTypeHint').textContent = !track
      ? '點播歌曲後即可一鍵切換左伴右原 / 左原右伴 / 立體聲'
      : (hasSidecar || isMultiTrack)
        ? '此歌為雙音軌／外掛伴唱，直接點上方「伴唱 / 原唱」切換音軌'
        : !vocalSupported
          ? '此歌曲為單聲道，不支援聲道切換'
          : '選「立體聲」時，切伴唱自動消人聲、切原唱播正常立體聲';

    // 音量與靜音狀態（清楚區分現況與點擊動作）
    setStateTag(
      $('volStateBadge'),
      isMuted ? '● 已靜音 (0%)' : (maxVol < 100 ? `${appVol}% / 上限 ${maxVol}%` : `${appVol}%`),
      isMuted ? 'st-danger' : 'st-default'
    );
    const restorePreview = Math.max(20, Math.min(maxVol, volumeBeforeMute || 80));
    $('muteToggleBtn').textContent = isMuted ? `🔊 恢復 (${restorePreview}%)` : '🔇 靜音';
    $('muteToggleBtn').classList.toggle('danger-active', isMuted);
    $('volume').max = String(maxVol);
    if (!volumeDragging) {
      $('volume').value = String(appVol);
    }

    const sysMax = Number(s.systemVolumeMax || 0);
    const sysVol = Number(s.systemVolume || 0);
    $('sysVolGroup').classList.toggle('hidden', sysMax <= 0);
    if (sysMax > 0) {
      $('sysVolValue').textContent = `${sysVol} / ${sysMax}`;
    }

    $('posTime').textContent = fmtTime(pos);
    $('durTime').textContent = fmtTime(dur);
    const seekBar = $('seekBar');
    seekBar.disabled = dur <= 0;
    if (!seekDragging) {
      seekBar.value = dur > 0 ? String(Math.round((pos / dur) * 1000)) : '0';
    }

    if ((track?.id || null) !== prevTrackId) {
      syncSongCardQueueBadges();
    }
  }

  function rebuildQueueIndex(items = []) {
    const map = new Map();
    items.forEach((item, idx) => {
      const sid = item.song?.id;
      if (!sid) return;
      if (!map.has(sid)) map.set(sid, []);
      map.get(sid).push(idx + 1);
    });
    queuePositionMap = map;
  }

  function liveBadgeHtmlForSong(songId) {
    const playingId = latestState.currentTrack?.id;
    const positions = queuePositionMap.get(songId) || [];
    const tags = [];
    if (playingId && playingId === songId) {
      tags.push('<span class="song-live-tag playing">▶ 播放中</span>');
    }
    if (positions.length > 0) {
      const countText = positions.length > 1 ? ` ×${positions.length}` : '';
      tags.push(`<span class="song-live-tag queued">待播 #${positions[0]}${countText}</span>`);
    }
    return tags.join('');
  }

  function syncSongCardQueueBadges() {
    const playingId = latestState.currentTrack?.id || null;
    document.querySelectorAll('.song[data-song-id], .yt-card[data-song-id]').forEach((card) => {
      const sid = card.dataset.songId;
      const isPlaying = !!playingId && playingId === sid;
      const positions = queuePositionMap.get(sid) || [];
      card.classList.toggle('song-is-playing', isPlaying);
      card.classList.toggle('song-is-queued', !isPlaying && positions.length > 0);
      const slot = card.querySelector('.song-live-slot');
      if (slot) slot.innerHTML = liveBadgeHtmlForSong(sid);
    });
  }

  function formatViews(views) {
    const n = Number(views || 0);
    if (!Number.isFinite(n) || n <= 0) return '';
    if (n >= 100_000_000) return `${(n / 100_000_000).toFixed(1)}億次觀看`;
    if (n >= 10_000) return `${(n / 10_000).toFixed(1)}萬次觀看`;
    return `${n.toLocaleString()}次觀看`;
  }

  function renderSongCards(songs, options = {}) {
    const { showRankOffset = -1, showFavListTags = false } = options;
    const playingId = latestState.currentTrack?.id || null;
    const listNameMap = new Map(favoriteLists.map((l) => [l.id, l.name]));
    return songs.map((song, idx) => {
      const listIds = Array.isArray(song.favoriteListIds)
        ? song.favoriteListIds
        : (song.isFavorite ? ['default'] : []);
      songFavoriteListsMap.set(song.id, new Set(listIds));
      songTitleCache.set(song.id, song.title);
      const fav = listIds.length > 0;
      const isYt = song.source === 'youtube';
      const isPlaying = !!playingId && playingId === song.id;
      const positions = queuePositionMap.get(song.id) || [];
      const cardStateCls = isPlaying ? 'song-is-playing' : (positions.length > 0 ? 'song-is-queued' : '');
      const metaParts = [
        (song.artists || []).join('、') || (isYt ? 'YouTube' : '未知歌手'),
        song.language || '',
        (!isYt && song.wordCount > 0) ? `${song.wordCount} 字` : '',
        (isYt && song.durationMs > 0) ? fmtTime(song.durationMs) : ''
      ].filter(Boolean);
      if (song.hasLyrics) metaParts.push('含歌詞');
      if (song.hasSidecarAudio) metaParts.push('外掛伴唱');
      if (song.channelMap === 'STEREO_VOCAL_CANCEL') metaParts.push('立體聲');
      if (!song.available) metaParts.push('檔案不可用');
      if (song._playedAt) {
        const d = new Date(song._playedAt);
        metaParts.push(`${d.getHours().toString().padStart(2, '0')}:${d.getMinutes().toString().padStart(2, '0')} 唱過`);
      }
      const rankHtml = showRankOffset >= 0
        ? `<div class="song-rank ${showRankOffset + idx < 3 ? 'top' : ''}">${showRankOffset + idx + 1}</div>`
        : '';
      const ytHtml = isYt ? '<span class="yt-pill">YT</span>' : '';
      const codeHtml = (!isYt && song.songCode)
        ? `<span class="code-pill">#${esc(song.songCode)}</span>`
        : '';
      const favTagsHtml = (showFavListTags && listIds.length > 0)
        ? `<div class="fav-list-tags">${listIds.map((id) => `<span class="fav-list-tag">★ ${esc(listNameMap.get(id) || '預設收藏')}</span>`).join('')}</div>`
        : '';
      return `
        <div class="song ${cardStateCls}" data-song-id="${esc(song.id)}">
          ${rankHtml}
          <div class="songmain">
            <div class="songtitle">${ytHtml}${codeHtml}${esc(song.title)}<span class="song-live-slot">${liveBadgeHtmlForSong(song.id)}</span></div>
            <div class="songmeta">${esc(metaParts.join(' · '))}</div>
            ${favTagsHtml}
          </div>
          <div class="song-actions">
            <button type="button" class="btn-fav ${fav ? 'fav-on' : ''}" data-fav="${esc(song.id)}" data-fav-on="${fav ? '1' : '0'}" aria-label="收藏">${fav ? '★' : '☆'}</button>
            <button type="button" class="primary" data-add="${esc(song.id)}" ${song.available ? '' : 'disabled'}>點歌</button>
            <button type="button" data-insert="${esc(song.id)}" ${song.available ? '' : 'disabled'}>插播</button>
          </div>
        </div>
      `;
    }).join('');
  }

  function renderYouTubeCards(items) {
    const playingId = latestState.currentTrack?.id || null;
    return items.map((item) => {
      ytItemCache.set(item.videoId, item);
      const isPlaying = !!playingId && playingId === item.songId;
      const positions = queuePositionMap.get(item.songId) || [];
      const cardStateCls = isPlaying ? 'song-is-playing' : (positions.length > 0 ? 'song-is-queued' : '');
      const metaParts = [
        item.uploader || 'YouTube',
        formatViews(item.viewCount)
      ].filter(Boolean);
      const durBadge = item.isLive
        ? '<span class="yt-dur-badge">直播</span>'
        : (item.durationMs > 0 ? `<span class="yt-dur-badge">${fmtTime(item.durationMs)}</span>` : '');
      const thumbHtml = item.thumbnailUrl
        ? `<img class="yt-thumb" src="${esc(item.thumbnailUrl)}" alt="" loading="lazy" referrerpolicy="no-referrer">`
        : '<div class="yt-thumb-fallback" aria-hidden="true">▶</div>';
      const liveTag = item.isLive ? '<span class="yt-live-pill">不支援直播</span>' : '';
      return `
        <div class="yt-card ${cardStateCls}" data-song-id="${esc(item.songId)}">
          <div class="yt-card-top">
            <div class="yt-thumb-wrap">
              ${thumbHtml}
              ${durBadge}
            </div>
            <div class="songmain">
              <div class="songtitle">${esc(item.title)}${liveTag}<span class="song-live-slot">${liveBadgeHtmlForSong(item.songId)}</span></div>
              <div class="songmeta">${esc(metaParts.join(' · '))}</div>
            </div>
          </div>
          <div class="yt-card-actions">
            <button type="button" class="primary" data-yt-add="${esc(item.videoId)}" ${item.isLive ? 'disabled' : ''}>點歌</button>
            <button type="button" data-yt-insert="${esc(item.videoId)}" ${item.isLive ? 'disabled' : ''}>插播</button>
          </div>
        </div>
      `;
    }).join('');
  }

  function flashOrderButton(btn, label) {
    if (!btn) return;
    if (!btn.dataset.origLabel) btn.dataset.origLabel = btn.textContent;
    btn.textContent = label;
    btn.classList.add('btn-added-flash');
    clearTimeout(btn._flashTimer);
    btn._flashTimer = setTimeout(() => {
      btn.textContent = btn.dataset.origLabel || '點歌';
      btn.classList.remove('btn-added-flash');
    }, 1100);
  }

  function disarmClearQueue() {
    clearQueueArmed = false;
    clearTimeout(clearQueueArmTimer);
    const btn = $('clearQueueBtn');
    if (btn) {
      btn.textContent = '清空待播';
      btn.classList.remove('danger-confirming');
    }
  }

  function switchTab(tab) {
    activeTab = tab;
    disarmClearQueue();
    document.querySelectorAll('.nav-btn').forEach((b) => b.classList.toggle('active', b.dataset.tab === tab));
    document.querySelectorAll('.tab-view').forEach((v) => v.classList.toggle('hidden', v.id !== `view-${tab}`));

    if (tab === 'artists' && !artistItems.length && !artistLoading) {
      loadArtists(true);
    } else if (tab === 'charts' && !$('chartsResults').children.length) {
      loadCharts(true);
    } else if (tab === 'favorites') {
      loadFavoriteLists().then(() => loadFavorites(true)).catch((e) => toast(e.message));
    } else if (tab === 'queue') {
      refreshQueue();
    }
  }

  // ===== 搜尋頁與單點 Chip 篩選 =====
  function renderWordCountChips() {
    const chips = [
      `<button type="button" class="chip ${filterWordCount === '' ? 'active' : ''}" data-filter-words="">全部</button>`,
      ...availableWordCounts.map((cnt) => (
        `<button type="button" class="chip ${String(filterWordCount) === String(cnt) ? 'active' : ''}" data-filter-words="${cnt}">${cnt} 字</button>`
      ))
    ];
    $('wordCountChips').innerHTML = chips.join('');
  }

  function syncFilterChipsVisuals() {
    document.querySelectorAll('[data-filter-type]').forEach((b) => {
      b.classList.toggle('active', b.dataset.filterType === filterSingerType);
    });
    document.querySelectorAll('[data-filter-words]').forEach((b) => {
      b.classList.toggle('active', b.dataset.filterWords === String(filterWordCount));
    });
  }

  function renderActiveFilterBar() {
    const pills = [];
    if (filterLanguage) pills.push(`<button type="button" class="active-filter-pill" data-remove-filter="language">語種：${esc(filterLanguage)} ✕</button>`);
    if (filterSingerType) pills.push(`<button type="button" class="active-filter-pill" data-remove-filter="type">類型：${esc(filterSingerType)} ✕</button>`);
    if (filterWordCount) pills.push(`<button type="button" class="active-filter-pill" data-remove-filter="words">${esc(filterWordCount)} 字 ✕</button>`);
    if ($('artist').value) pills.push(`<button type="button" class="active-filter-pill" data-remove-filter="artist">歌星：${esc($('artist').value)} ✕</button>`);
    if ($('duetOnly').checked) pills.push('<button type="button" class="active-filter-pill" data-remove-filter="duet">對唱／合唱 ✕</button>');

    const bar = $('activeFilterBar');
    if (!pills.length) {
      bar.classList.add('hidden');
      bar.innerHTML = '';
      return;
    }
    pills.push('<button type="button" class="active-filter-clear" data-quick-reset="1">清除全部</button>');
    bar.innerHTML = pills.join('');
    bar.classList.remove('hidden');
  }

  function renderQuickChips() {
    const duetOn = $('duetOnly').checked;
    const chips = [
      `<button type="button" class="chip ${duetOn ? 'active' : ''}" data-quick-duet="1">👥 對唱／合唱</button>`,
      ...availableLanguages.map((lang) => (
        `<button type="button" class="chip ${filterLanguage === lang ? 'active' : ''}" data-quick-lang="${esc(lang)}">${esc(lang)}</button>`
      ))
    ];
    $('quickChips').innerHTML = chips.join('');
    syncFilterChipsVisuals();
    renderActiveFilterBar();
    updateFilterToggleLabel();
  }

  function updateFilterToggleLabel() {
    const activeCount = [
      filterLanguage,
      $('artist').value,
      filterSingerType,
      filterWordCount,
      $('duetOnly').checked ? '1' : ''
    ].filter(Boolean).length;
    const suffix = filtersOpen ? '▴' : '▾';
    const btn = $('toggleFilters');
    btn.textContent = activeCount > 0 ? `篩選 (${activeCount}) ${suffix}` : `篩選 ${suffix}`;
    btn.classList.toggle('has-active', activeCount > 0);
    btn.setAttribute('aria-expanded', String(filtersOpen));
  }

  async function loadSearch(reset = true) {
    if (reset) searchPage = 0;
    const seq = ++searchSeq;
    const q = $('search').value.trim();
    $('clearSearch').classList.toggle('hidden', !q);
    renderQuickChips();

    const hasCriteria = Boolean(
      q ||
      filterLanguage ||
      filterWordCount ||
      $('artist').value ||
      filterSingerType ||
      $('duetOnly').checked
    );
    if (!hasCriteria) {
      searchLoading = false;
      $('searchLoading').classList.add('hidden');
      $('more').classList.add('hidden');
      $('results').innerHTML = '<div class="empty">請輸入歌名、歌手或拼音／注音首字母，或點選上方語系／篩選條件開始點歌。</div>';
      return;
    }

    const params = new URLSearchParams({
      q,
      page: String(searchPage),
      pageSize: String(SONG_PAGE_SIZE)
    });
    if (filterLanguage) params.set('language', filterLanguage);
    if (filterWordCount) params.set('wordCount', String(filterWordCount));
    if ($('artist').value) params.set('artist', $('artist').value);
    if (filterSingerType) params.set('type', filterSingerType);
    if ($('duetOnly').checked) params.set('duet', 'true');

    searchLoading = true;
    $('searchLoading').classList.remove('hidden');
    try {
      const list = await api(`/api/v1/songs?${params}`);
      if (seq !== searchSeq) return;
      const html = renderSongCards(list);
      if (reset && !list.length) {
        const ytFallback = q
          ? `<button type="button" class="primary" data-jump-yt="${esc(q)}">▶ 改用 YouTube 搜尋「${esc(q)}」</button>`
          : '';
        $('results').innerHTML = `
          <div class="empty">
            <div>本機曲庫沒有符合條件的歌曲，試試縮短關鍵字或切換 YouTube 線上點歌。</div>
            ${ytFallback}
            <button type="button" class="ghost-btn" data-quick-reset="1">重設搜尋與篩選</button>
          </div>`;
      } else {
        appendOrReplaceHtml($('results'), html, reset);
      }
      $('more').classList.toggle('hidden', list.length < SONG_PAGE_SIZE);
    } catch (e) {
      if (seq === searchSeq) toast(e.message);
    } finally {
      if (seq === searchSeq) {
        searchLoading = false;
        $('searchLoading').classList.add('hidden');
      }
    }
  }

  function switchSearchSource(source, autoQuery = '') {
    searchSource = source === 'youtube' ? 'youtube' : 'local';
    const isYt = searchSource === 'youtube';
    document.querySelectorAll('[data-search-source]').forEach((b) => {
      const active = b.dataset.searchSource === searchSource;
      b.classList.toggle('active', active);
      b.setAttribute('aria-selected', String(active));
    });
    $('toggleFilters').classList.toggle('hidden', isYt);
    $('localSearchBox').classList.toggle('hidden', isYt);
    $('localResultsPanel').classList.toggle('hidden', isYt);
    $('ytSearchBox').classList.toggle('hidden', !isYt);
    $('ytResultsPanel').classList.toggle('hidden', !isYt);

    if (isYt) {
      if (autoQuery) {
        $('ytSearch').value = autoQuery;
        $('clearYtSearch').classList.toggle('hidden', !autoQuery.trim());
        loadYouTubeSearch(true);
      } else {
        const localQ = $('search').value.trim();
        if (!$('ytSearch').value.trim() && localQ) {
          $('ytSearch').value = localQ;
          $('clearYtSearch').classList.remove('hidden');
        }
        setTimeout(() => { try { $('ytSearch').focus(); } catch (_) {} }, 40);
      }
    }
  }

  async function loadYouTubeSearch(reset = true) {
    const q = $('ytSearch').value.trim();
    $('clearYtSearch').classList.toggle('hidden', !q);
    if (!q) {
      ytNextPage = null;
      $('ytMore').classList.add('hidden');
      $('ytResults').innerHTML = '<div class="empty">輸入歌名或貼上 YouTube 連結後點擊「搜尋」即可線上點歌。</div>';
      return;
    }
    if (!reset && (!ytNextPage || ytLoading)) return;
    if (reset) {
      ytNextPage = null;
      ytLastQuery = q;
      ytItemCache.clear();
    }
    const seq = ++ytSeq;
    ytLoading = true;
    $('ytLoading').classList.remove('hidden');
    $('ytSearchBtn').disabled = true;
    try {
      const params = new URLSearchParams({ q: reset ? q : ytLastQuery });
      if (!reset && ytNextPage) params.set('nextPage', ytNextPage);
      const data = await api(`/api/v1/youtube/search?${params}`);
      if (seq !== ytSeq) return;
      const items = Array.isArray(data.items) ? data.items : [];
      ytNextPage = data.nextPageToken || null;
      const html = renderYouTubeCards(items);
      if (reset && !items.length) {
        $('ytResults').innerHTML = '<div class="empty">在 YouTube 找不到相關影片，請換個關鍵字或直接貼上影片網址。</div>';
      } else {
        appendOrReplaceHtml($('ytResults'), html, reset);
      }
      $('ytMore').classList.toggle('hidden', !ytNextPage);
    } catch (e) {
      if (seq === ytSeq) {
        toast(e.message || 'YouTube 搜尋失敗');
        if (reset) {
          $('ytResults').innerHTML = `<div class="empty">YouTube 搜尋失敗：${esc(e.message || '請確認主機已連上網路')}</div>`;
        }
      }
    } finally {
      if (seq === ytSeq) {
        ytLoading = false;
        $('ytLoading').classList.add('hidden');
        $('ytSearchBtn').disabled = false;
      }
    }
  }

  // ===== 獨立歌手瀏覽（完整分頁，不設 500 位上限） =====
  function renderArtistGrid() {
    const query = $('artistSearch').value.trim().toLowerCase();
    $('clearArtistSearch').classList.toggle('hidden', !query);
    const filtered = query
      ? artistItems.filter((name) => name.toLowerCase().includes(query))
      : artistItems;

    $('artistsMeta').textContent = artistHasMore
      ? `已載入 ${artistItems.length} 位`
      : `共 ${artistItems.length} 位`;

    if (!filtered.length) {
      $('artistsList').innerHTML = `<div class="empty" style="grid-column:1/-1">${
        query ? `找不到包含「${esc(query)}」的歌手` : '目前此分類尚無歌手資料'
      }</div>`;
    } else {
      $('artistsList').innerHTML = filtered.map((name) => `
        <button type="button" class="artist-card" data-pick-artist="${esc(name)}">
          <span class="artist-name">${esc(name)}</span>
          <span class="artist-arrow" aria-hidden="true">›</span>
        </button>
      `).join('');
    }
    $('loadMoreArtists').classList.toggle('hidden', !artistHasMore || !!query);
  }

  async function loadArtists(reset = true, loadAllForSearch = false) {
    if (!reset && artistLoading) return;
    if (reset) {
      artistSeq++;
      artistNextPage = 0;
      artistHasMore = true;
      artistItems = [];
      renderArtistGrid();
    }
    const seq = artistSeq;
    const requestedType = artistType;
    artistLoading = true;
    $('artistsLoading').classList.remove('hidden');
    try {
      const seen = new Set(artistItems);
      do {
        const params = new URLSearchParams({
          page: String(artistNextPage),
          pageSize: String(ARTIST_PAGE_SIZE)
        });
        if (requestedType) params.set('type', requestedType);
        const chunk = await api(`/api/v1/categories/artists?${params}`);
        if (seq !== artistSeq) return;
        for (const name of chunk) {
          if (!seen.has(name)) {
            seen.add(name);
            artistItems.push(name);
          }
        }
        artistHasMore = chunk.length >= ARTIST_PAGE_SIZE;
        artistNextPage++;
        renderArtistGrid();
      } while (loadAllForSearch && artistHasMore);
      if (seq === artistSeq && requestedType === '') {
        allArtistsCache = artistItems.slice();
        syncArtistDropdown();
      }
    } catch (e) {
      if (seq === artistSeq) toast(e.message);
    } finally {
      if (seq === artistSeq) {
        artistLoading = false;
        $('artistsLoading').classList.add('hidden');
        renderArtistGrid();
      }
    }
  }

  const MAX_PRELOAD_ARTIST_PAGES = 5;

  async function preloadAllArtists() {
    const seq = ++preloadSeq;
    const loaded = [];
    const seen = new Set();
    let page = 0;
    try {
      while (page < MAX_PRELOAD_ARTIST_PAGES) {
        const params = new URLSearchParams({
          page: String(page),
          pageSize: String(ARTIST_PAGE_SIZE)
        });
        const chunk = await api(`/api/v1/categories/artists?${params}`);
        if (seq !== preloadSeq) return;
        for (const name of chunk) {
          if (!seen.has(name)) {
            seen.add(name);
            loaded.push(name);
          }
        }
        allArtistsCache = loaded.slice();
        syncArtistDropdown();
        if (artistType === '' && !artistLoading && artistItems.length <= loaded.length) {
          artistItems = loaded.slice();
          artistHasMore = chunk.length >= ARTIST_PAGE_SIZE;
          artistNextPage = page + 1;
          if (activeTab === 'artists') renderArtistGrid();
        }
        if (chunk.length < ARTIST_PAGE_SIZE) break;
        page++;
      }
    } catch (_) {
      // 背景預載失敗不干擾主流程，切至歌手頁仍可觸發重試
    }
  }

  function syncArtistDropdown() {
    const current = $('artist').value;
    const options = ['<option value="">全部歌星</option>']
      .concat(allArtistsCache.map((x) => `<option value="${esc(x)}">${esc(x)}</option>`));
    $('artist').innerHTML = options.join('');
    if (current) $('artist').value = current;
  }

  async function openArtistDetail(name) {
    selectedArtist = name;
    artistSongsPage = 0;
    $('artistSongSearch').value = '';
    $('clearArtistSongSearch').classList.add('hidden');
    $('selectedArtistTitle').textContent = name;
    $('artistsListPane').classList.add('hidden');
    $('artistSongsPane').classList.remove('hidden');
    await loadArtistSongs(true);
  }

  function backToArtistList() {
    selectedArtist = null;
    $('artistSongsPane').classList.add('hidden');
    $('artistsListPane').classList.remove('hidden');
  }

  async function loadArtistSongs(reset = true) {
    if (!selectedArtist) return;
    if (reset) artistSongsPage = 0;
    const seq = ++artistSongsSeq;
    const q = $('artistSongSearch').value.trim();
    $('clearArtistSongSearch').classList.toggle('hidden', !q);
    const params = new URLSearchParams({
      artist: selectedArtist,
      q,
      page: String(artistSongsPage),
      pageSize: String(SONG_PAGE_SIZE)
    });
    artistSongsLoading = true;
    $('artistSongsLoading').classList.remove('hidden');
    try {
      const list = await api(`/api/v1/songs?${params}`);
      if (seq !== artistSongsSeq) return;
      const html = renderSongCards(list);
      if (reset && !list.length) {
        $('artistSongsResults').innerHTML = '<div class="empty">此歌手目前沒有符合條件的可播放歌曲</div>';
      } else {
        appendOrReplaceHtml($('artistSongsResults'), html, reset);
      }
      $('moreArtistSongs').classList.toggle('hidden', list.length < SONG_PAGE_SIZE);
    } catch (e) {
      if (seq === artistSongsSeq) toast(e.message);
    } finally {
      if (seq === artistSongsSeq) {
        artistSongsLoading = false;
        $('artistSongsLoading').classList.add('hidden');
      }
    }
  }

  // ===== 排行 / 最新 / 已唱 =====
  async function loadCharts(reset = true) {
    if (reset) chartPage = 0;
    const seq = ++chartSeq;
    const mode = chartMode;
    const url = mode === 'recent'
      ? `/api/v1/songs/recent?page=${chartPage}&pageSize=${SONG_PAGE_SIZE}`
      : mode === 'history'
        ? `/api/v1/history?page=${chartPage}&pageSize=${SONG_PAGE_SIZE}`
        : `/api/v1/songs/popular?page=${chartPage}&pageSize=${SONG_PAGE_SIZE}`;

    chartsLoading = true;
    $('chartsLoading').classList.remove('hidden');
    try {
      const list = await api(url);
      if (seq !== chartSeq) return;
      const normalized = list.map((item) => (
        mode === 'history' ? { ...item.song, _playedAt: item.playedAt } : item
      ));
      const rankOffset = mode === 'popular' ? chartPage * SONG_PAGE_SIZE : -1;
      const html = renderSongCards(normalized, { showRankOffset: rankOffset });
      if (reset && !normalized.length) {
        const emptyMap = {
          popular: '尚無熱門點播排行資料',
          recent: '尚無最近加入的歌曲',
          history: '尚無已唱紀錄'
        };
        $('chartsResults').innerHTML = `<div class="empty">${emptyMap[mode]}</div>`;
      } else {
        appendOrReplaceHtml($('chartsResults'), html, reset);
      }
      $('moreCharts').classList.toggle('hidden', list.length < SONG_PAGE_SIZE);
    } catch (e) {
      if (seq === chartSeq) toast(e.message);
    } finally {
      if (seq === chartSeq) {
        chartsLoading = false;
        $('chartsLoading').classList.add('hidden');
      }
    }
  }

  // ===== 個人收藏項目與收藏清單 =====
  function hasCustomFavoriteLists() {
    return favoriteLists.some((l) => !l.isDefault);
  }

  function disarmFavDelete() {
    favDeleteArmedId = null;
    clearTimeout(favDeleteArmTimer);
  }

  function syncSongFavButtons(songId, listIds) {
    const ids = Array.isArray(listIds) ? listIds : [];
    songFavoriteListsMap.set(songId, new Set(ids));
    const isOn = ids.length > 0;
    document.querySelectorAll('[data-fav]').forEach((btn) => {
      if (btn.dataset.fav !== songId) return;
      btn.dataset.favOn = isOn ? '1' : '0';
      btn.classList.toggle('fav-on', isOn);
      btn.textContent = isOn ? '★' : '☆';
    });
  }

  function renderFavoriteListChips() {
    const container = $('favListChips');
    if (!container) return;
    const chips = [
      `<button type="button" class="chip ${selectedFavListId === '' ? 'active' : ''}" data-fav-list-tab="">全部</button>`,
      ...favoriteLists.map((list) => (
        `<button type="button" class="chip ${selectedFavListId === list.id ? 'active' : ''}" data-fav-list-tab="${esc(list.id)}">${esc(list.name)} (${list.songCount})</button>`
      )),
      '<button type="button" class="chip chip-add" data-open-fav-manage="add">＋ 新增項目</button>'
    ];
    container.innerHTML = chips.join('');
    renderFavoriteListContextBar();
  }

  function renderFavoriteListContextBar() {
    const bar = $('favListContextBar');
    if (!bar) return;
    const current = favoriteLists.find((l) => l.id === selectedFavListId && !l.isDefault);
    if (!current) {
      bar.classList.add('hidden');
      bar.innerHTML = '';
      return;
    }
    const armed = favDeleteArmedId === current.id;
    bar.innerHTML = `
      <span>目前項目：<strong>${esc(current.name)}</strong>（${current.songCount} 首）</span>
      <div class="fav-context-actions">
        <button type="button" class="ghost-btn" data-quick-rename-fav="${esc(current.id)}">改名</button>
        <button type="button" class="btn-danger ${armed ? 'danger-confirming' : ''}" data-quick-delete-fav="${esc(current.id)}">${
          armed ? `再點確認刪除（清掉 ${current.songCount} 首）` : '刪除項目'
        }</button>
      </div>
    `;
    bar.classList.remove('hidden');
  }

  function applyFavoriteLists(lists) {
    favoriteLists = Array.isArray(lists) ? lists : [];
    if (selectedFavListId && !favoriteLists.some((l) => l.id === selectedFavListId)) {
      selectedFavListId = '';
    }
    renderFavoriteListChips();
    return favoriteLists;
  }

  async function loadFavoriteLists() {
    const lists = await api('/api/v1/favorite-lists');
    return applyFavoriteLists(lists);
  }

  async function loadFavorites(reset = true) {
    if (reset) favPage = 0;
    const seq = ++favSeq;
    favLoading = true;
    $('favoritesLoading').classList.remove('hidden');
    try {
      const params = new URLSearchParams({
        page: String(favPage),
        pageSize: String(SONG_PAGE_SIZE)
      });
      if (selectedFavListId) params.set('listId', selectedFavListId);
      const list = await api(`/api/v1/favorites?${params}`);
      if (seq !== favSeq) return;
      const showTags = selectedFavListId === '' && hasCustomFavoriteLists();
      const html = renderSongCards(list, { showFavListTags: showTags });
      if (reset && !list.length) {
        const currentList = favoriteLists.find((l) => l.id === selectedFavListId);
        const msg = currentList
          ? `「${esc(currentList.name)}」尚未收藏任何歌曲，點擊歌曲旁的 ☆ 即可加入此項目。`
          : '尚未收藏任何歌曲，點擊歌曲旁的 ☆ 即可加入收藏。';
        $('favoritesResults').innerHTML = `<div class="empty">${msg}</div>`;
      } else {
        appendOrReplaceHtml($('favoritesResults'), html, reset);
      }
      $('moreFavorites').classList.toggle('hidden', list.length < SONG_PAGE_SIZE);
    } catch (e) {
      if (seq === favSeq) toast(e.message);
    } finally {
      if (seq === favSeq) {
        favLoading = false;
        $('favoritesLoading').classList.add('hidden');
      }
    }
  }

  function openFavPicker(songId) {
    favPickerSongId = songId;
    favPickerSelected = new Set(songFavoriteListsMap.get(songId) || []);
    $('favPickerTitle').textContent = songTitleCache.get(songId) || '選擇收藏項目';
    $('favPickerNewName').value = '';
    renderFavPickerList();
    $('favPickerSheet').classList.remove('hidden');
  }

  function closeFavPicker() {
    favPickerSongId = null;
    $('favPickerSheet').classList.add('hidden');
  }

  function renderFavPickerList() {
    const box = $('favPickerList');
    if (!box) return;
    box.innerHTML = favoriteLists.map((list) => {
      const checked = favPickerSelected.has(list.id);
      return `
        <button type="button" class="fav-picker-row ${checked ? 'checked' : ''}" data-picker-toggle-list="${esc(list.id)}">
          <span class="fav-picker-left">
            <span class="fav-check-box" aria-hidden="true">${checked ? '✓' : ''}</span>
            <span class="fav-picker-name">${esc(list.name)}</span>
          </span>
          <span class="fav-picker-count">${list.songCount} 首</span>
        </button>
      `;
    }).join('');
  }

  async function saveFavPickerSelection() {
    if (!favPickerSongId) return;
    const songId = favPickerSongId;
    const listIds = Array.from(favPickerSelected);
    haptic(14);
    $('saveFavPickerBtn').disabled = true;
    try {
      const res = await api('/api/v1/favorites/membership', {
        method: 'POST',
        body: JSON.stringify({ songId, listIds })
      });
      const updatedIds = res.favoriteListIds || listIds;
      syncSongFavButtons(songId, updatedIds);
      closeFavPicker();
      await loadFavoriteLists();
      if (activeTab === 'favorites') await loadFavorites(true);
      if (updatedIds.length > 0) {
        const names = updatedIds
          .map((id) => favoriteLists.find((l) => l.id === id)?.name)
          .filter(Boolean);
        toast(`已收藏至：${names.join('、') || '我的收藏'}`);
      } else {
        toast('已從所有收藏項目移除');
      }
    } catch (err) {
      toast(err.message);
    } finally {
      $('saveFavPickerBtn').disabled = false;
    }
  }

  function openFavManageSheet(focusInput = false, editListId = null) {
    disarmFavDelete();
    favManageEditingId = editListId;
    $('favManageNewName').value = '';
    renderFavManageSheet();
    $('favManageSheet').classList.remove('hidden');
    if (focusInput) {
      setTimeout(() => { try { $('favManageNewName').focus(); } catch (_) {} }, 50);
    }
  }

  function closeFavManageSheet() {
    disarmFavDelete();
    favManageEditingId = null;
    $('favManageSheet').classList.add('hidden');
  }

  function renderFavManageSheet() {
    const existingLower = new Set(favoriteLists.map((l) => l.name.toLowerCase()));
    const availablePresets = FAV_PRESET_NAMES.filter((name) => !existingLower.has(name.toLowerCase()));
    $('favPresetChips').innerHTML = availablePresets.length
      ? availablePresets.map((name) => `<button type="button" class="chip" data-fav-preset="${esc(name)}">＋ ${esc(name)}</button>`).join('')
      : '';
    $('favPresetChips').classList.toggle('hidden', !availablePresets.length);

    $('favManageList').innerHTML = favoriteLists.map((list) => {
      if (list.isDefault) {
        return `
          <div class="fav-manage-row">
            <div class="fav-manage-row-top">
              <div class="fav-manage-info">
                <div class="fav-manage-name">★ ${esc(list.name)}</div>
                <div class="fav-manage-meta">系統預設 · ${list.songCount} 首歌曲</div>
              </div>
              <span class="badge">預設</span>
            </div>
          </div>
        `;
      }
      const isEditing = favManageEditingId === list.id;
      const isArmed = favDeleteArmedId === list.id;
      return `
        <div class="fav-manage-row">
          <div class="fav-manage-row-top">
            <div class="fav-manage-info">
              <div class="fav-manage-name">👤 ${esc(list.name)}</div>
              <div class="fav-manage-meta">${list.songCount} 首收藏歌曲</div>
            </div>
            <div class="fav-manage-actions">
              <button type="button" class="ghost-btn" data-manage-edit-list="${esc(list.id)}">${isEditing ? '取消' : '改名'}</button>
              <button type="button" class="btn-danger ${isArmed ? 'danger-confirming' : ''}" data-manage-delete-list="${esc(list.id)}">${
                isArmed ? `再點確認刪除 (${list.songCount}首)` : '刪除'
              }</button>
            </div>
          </div>
          ${isEditing ? `
            <div class="fav-rename-row">
              <input type="text" maxlength="16" value="${esc(list.name)}" data-rename-input="${esc(list.id)}" placeholder="輸入新名稱">
              <button type="button" class="primary" data-manage-save-rename="${esc(list.id)}">儲存</button>
            </div>
          ` : ''}
        </div>
      `;
    }).join('');
  }

  async function createPersonalFavoriteList(rawName, { selectInPicker = false, selectInTab = false } = {}) {
    const name = String(rawName || '').trim();
    if (!name) {
      toast('請輸入個人項目名稱');
      return null;
    }
    haptic(14);
    try {
      const created = await api('/api/v1/favorite-lists', {
        method: 'POST',
        body: JSON.stringify({ name })
      });
      await loadFavoriteLists();
      if (selectInPicker && created?.id) {
        favPickerSelected.add(created.id);
        renderFavPickerList();
      }
      if (selectInTab && created?.id) {
        selectedFavListId = created.id;
        renderFavoriteListChips();
        if (activeTab === 'favorites') await loadFavorites(true);
      }
      if (!$('favManageSheet').classList.contains('hidden')) {
        renderFavManageSheet();
      }
      toast(`已新增個人項目「${created.name}」`);
      return created;
    } catch (err) {
      toast(err.message);
      return null;
    }
  }

  async function deletePersonalFavoriteList(listId) {
    const target = favoriteLists.find((l) => l.id === listId);
    if (!target || target.isDefault) return;
    if (favDeleteArmedId !== listId) {
      favDeleteArmedId = listId;
      clearTimeout(favDeleteArmTimer);
      favDeleteArmTimer = setTimeout(() => {
        disarmFavDelete();
        renderFavoriteListContextBar();
        if (!$('favManageSheet').classList.contains('hidden')) renderFavManageSheet();
      }, 4500);
      renderFavoriteListContextBar();
      if (!$('favManageSheet').classList.contains('hidden')) renderFavManageSheet();
      return;
    }
    disarmFavDelete();
    haptic(20);
    try {
      await api(`/api/v1/favorite-lists/${encodeURIComponent(listId)}`, { method: 'DELETE' });
      if (selectedFavListId === listId) selectedFavListId = '';
      if (favManageEditingId === listId) favManageEditingId = null;
      await loadFavoriteLists();
      if (!$('favManageSheet').classList.contains('hidden')) renderFavManageSheet();
      if (activeTab === 'favorites') await loadFavorites(true);
      else if (activeTab === 'search') await loadSearch(true);
      else if (activeTab === 'artists' && selectedArtist) await loadArtistSongs(true);
      else if (activeTab === 'charts') await loadCharts(true);
      toast(`已刪除「${target.name}」並清除該項目的收藏紀錄`);
    } catch (err) {
      toast(err.message);
    }
  }

  async function refreshQueueIfSocketClosed() {
    if (!ws || ws.readyState !== WebSocket.OPEN) {
      await refreshQueue();
    }
  }
  async function refreshQueue() {
    $('queueLoading').classList.remove('hidden');
    try {
      renderQueue(await api('/api/v1/queue'));
    } catch (e) {
      toast(e.message);
    } finally {
      $('queueLoading').classList.add('hidden');
    }
  }

  function formatQueueKeyLabel(k) {
    const num = Number(k);
    if (k === null || k === undefined || !Number.isFinite(num) || num === 0) return '原調';
    return num > 0 ? `+${num}` : `${num}`;
  }

  function formatKeyValueLabel(k) {
    const num = Number(k || 0);
    if (num > 0) return `+${num}`;
    if (num === 0) return '原調 (0)';
    return `${num}`;
  }

  function renderQueueKeySheetUi() {
    const k = Math.max(-6, Math.min(6, Number(activeQueueKeyValue || 0)));
    activeQueueKeyValue = k;
    $('queueKeyTitle').textContent = activeQueueKeySongTitle || '設定升降調';
    setStateTag(
      $('queueKeyCurrentTag'),
      k === 0 ? '原調 (0)' : (k > 0 ? `升 ${k} 調 (+${k})` : `降 ${-k} 調 (${k})`),
      k === 0 ? 'st-default' : 'st-warn'
    );
    document.querySelectorAll('[data-qk-preset]').forEach((b) => {
      const preset = Number(b.dataset.qkPreset);
      const isActive = preset === k;
      b.classList.toggle('active', isActive);
      const baseText = preset === 3 ? '女調 +3' : (preset === 0 ? '原調 0' : '男調 -3');
      b.textContent = isActive ? `✓ ${baseText}` : baseText;
    });
    const hasMem = activeQueueKeyRemembered !== null && activeQueueKeyRemembered !== undefined;
    $('queueKeyMemLabel').textContent = hasMem ? `已記憶：${formatKeyValueLabel(activeQueueKeyRemembered)}` : '尚未記憶此歌調性';
    $('queueKeyMemLabel').classList.toggle('saved', hasMem);
    $('queueKeyClearBtn').classList.toggle('hidden', !hasMem);
  }

  function openQueueKeySheet(entryId) {
    const item = latestQueue.find((it) => it.id === entryId);
    if (!item) return;
    activeQueueKeyEntryId = item.id;
    activeQueueKeySongId = item.song?.id || null;
    activeQueueKeySongTitle = item.song?.title || '';
    activeQueueKeyValue = (item.keySemitones !== null && item.keySemitones !== undefined) ? Number(item.keySemitones) : 0;
    activeQueueKeyRemembered = (item.song?.preferredKeySemitones !== null && item.song?.preferredKeySemitones !== undefined)
      ? Number(item.song.preferredKeySemitones)
      : null;
    renderQueueKeySheetUi();
    $('queueKeySheet').classList.remove('hidden');
  }

  function closeQueueKeySheet() {
    $('queueKeySheet').classList.add('hidden');
    activeQueueKeyEntryId = null;
    activeQueueKeySongId = null;
    activeQueueKeySongTitle = '';
  }

  async function applyQueueEntryKey(nextKey) {
    if (!activeQueueKeyEntryId) return;
    const clamped = Math.max(-6, Math.min(6, Number(nextKey)));
    const entryId = activeQueueKeyEntryId;
    activeQueueKeyValue = clamped;
    renderQueueKeySheetUi();
    const cached = latestQueue.find((it) => it.id === entryId);
    if (cached) cached.keySemitones = clamped;
    try {
      await api(`/api/v1/queue/${encodeURIComponent(entryId)}/key`, {
        method: 'PATCH',
        body: JSON.stringify({ keySemitones: clamped })
      });
      await refreshQueueIfSocketClosed();
    } catch (err) {
      toast(err.message);
    }
  }

  async function saveSongPreferredKey(songId, keySemitones, songTitle) {
    if (!songId) return null;
    const bodyKey = (keySemitones === null || keySemitones === undefined) ? null : Math.max(-6, Math.min(6, Number(keySemitones)));
    try {
      const res = await api(`/api/v1/songs/${encodeURIComponent(songId)}/key`, {
        method: 'PATCH',
        body: JSON.stringify({ keySemitones: bodyKey })
      });
      const saved = (res.preferredKeySemitones === null || res.preferredKeySemitones === undefined) ? null : Number(res.preferredKeySemitones);
      if (latestState.currentTrack && latestState.currentTrack.id === songId) {
        latestState.currentTrack.preferredKeySemitones = saved;
      }
      latestQueue.forEach((it) => {
        if (it.song && it.song.id === songId) it.song.preferredKeySemitones = saved;
      });
      if (activeQueueKeySongId === songId) {
        activeQueueKeyRemembered = saved;
        renderQueueKeySheetUi();
      }
      renderState(latestState);
      toast(saved === null
        ? `已清除${songTitle ? `《${songTitle}》` : '此歌'}的記憶調性`
        : `已記住${songTitle ? `《${songTitle}》` : '此歌'}調性：${formatKeyValueLabel(saved)}`);
      return saved;
    } catch (err) {
      toast(err.message);
      return undefined;
    }
  }

  function renderQueue(items = []) {
    latestQueue = items;
    rebuildQueueIndex(items);
    syncSongCardQueueBadges();
    disarmClearQueue();

    const nextItem = items[0];
    $('remoteNextSong').textContent = nextItem?.song?.title
      ? `下一首：${nextItem.song.title}${(nextItem.song.artists || []).length ? ` · ${nextItem.song.artists.join('、')}` : ''}`
      : '下一首：無';
    $('queueCount').textContent = `${items.length} 首`;
    $('navQueueBadge').textContent = String(items.length);
    $('clearQueueBtn').classList.toggle('hidden', !items.length);
    if (!items.length) {
      $('queue').innerHTML = '<div class="empty">待播清單目前是空的，到搜尋或歌手頁面點首好歌吧！</div>';
      return;
    }
    $('queue').innerHTML = items.map((item, i) => {
      const isYt = item.song?.source === 'youtube';
      const metaParts = [(item.song.artists || []).join('、') || (isYt ? 'YouTube' : '未知歌手')];
      if (item.requestedBy) metaParts.push(`點歌：${item.requestedBy}`);
      if (!item.available) metaParts.push('檔案不可用');
      return `
      <div class="queue-card ${i === 0 ? 'next-up' : ''}">
        <div class="queue-card-top">
          <div class="song-rank ${i === 0 ? 'top' : ''}">${i + 1}</div>
          <div class="songmain">
            <div class="songtitle">
              ${i === 0 ? '<span class="queue-next-pill">下一首</span>' : ''}
              ${isYt ? '<span class="yt-pill">YT</span>' : (item.song.songCode ? `<span class="code-pill">#${esc(item.song.songCode)}</span>` : '')}${esc(item.song.title)}
            </div>
            <div class="songmeta">${esc(metaParts.join(' · '))}</div>
          </div>
        </div>
        <div class="queue-actions-bar">
          <button type="button" class="btn-queue-key ${item.keySemitones !== null && item.keySemitones !== undefined && Number(item.keySemitones) !== 0 ? 'active' : ''}" data-queue-key="${esc(item.id)}" aria-label="預先設定升降調">${esc(formatQueueKeyLabel(item.keySemitones))}</button>
          ${i > 0 ? `<button type="button" class="btn-pin-top" data-move="${esc(item.id)}" data-position="0">⬆ 置頂</button>` : ''}
          ${i > 0 ? `<button type="button" data-move="${esc(item.id)}" data-position="${i - 1}" aria-label="上移">↑ 上移</button>` : ''}
          ${i < items.length - 1 ? `<button type="button" data-move="${esc(item.id)}" data-position="${i + 1}" aria-label="下移">↓ 下移</button>` : ''}
          <button type="button" class="btn-danger" data-remove="${esc(item.id)}" aria-label="移除">✕ 移除</button>
        </div>
      </div>
    `;
    }).join('');
  }

  async function command(cmd, value) {
    try {
      const payload = value !== undefined ? { command: cmd, value } : { command: cmd };
      await api('/api/v1/player/command', { method: 'POST', body: JSON.stringify(payload) });
      return true;
    } catch (e) {
      toast(e.message);
      return false;
    }
  }

  async function toggleMute() {
    const cur = Number(latestState.appVolume ?? 100);
    if (cur > 0) {
      volumeBeforeMute = cur;
      await command('volume', 0);
    } else {
      await command('volume', Math.max(20, Math.min(latestState.maxAppVolume ?? 100, volumeBeforeMute || 80)));
    }
  }

  async function toggleVocalMode() {
    if (latestState.vocalSwitchSupported === false) {
      toast('此歌曲為單聲道，不支援原伴唱切換');
      return;
    }
    haptic();
    const original = latestState.vocalMode === 'ORIGINAL';
    const ok = await command('vocal', original ? 0 : 1);
    if (ok) toast(original ? '已切回伴唱模式' : '已切換為原唱模式');
  }

  async function resetAllRemoteDefaults() {
    haptic(18);
    const tasks = [];
    if (Number(latestState.keySemitones || 0) !== 0) tasks.push(command('key', 0));
    if (latestState.playbackMode === 'LOOP_SINGLE') tasks.push(command('playbackMode', 0));
    if ((latestState.channelMode || 'NORMAL') !== 'NORMAL') tasks.push(command('channelMode', 0));
    if (Number(latestState.appVolume ?? 100) === 0) {
      tasks.push(command('volume', Math.max(20, Math.min(latestState.maxAppVolume ?? 100, volumeBeforeMute || 80))));
    }
    await Promise.all(tasks);
    toast('已還原原調、順序播放、正常聲道與音量');
  }

  async function refreshAll(skipInfo = false) {
    if (!skipInfo) {
      const info = await api('/api/v1/info');
      pinRequired = info.pinRequired;
      showPin();
    }
    const boot = await api('/api/v1/bootstrap');
    availableLanguages = Array.isArray(boot.languages) ? boot.languages : [];
    availableWordCounts = Array.isArray(boot.wordCounts) ? boot.wordCounts : [];
    renderWordCountChips();
    renderState(boot.state || {});
    renderQueue(boot.queue || []);
    applyFavoriteLists(boot.favoriteLists || []);
    await loadSearch(true);
  }

  function resetSearchFilters() {
    $('search').value = '';
    filterLanguage = '';
    filterSingerType = '';
    filterWordCount = '';
    $('artist').value = '';
    $('duetOnly').checked = false;
    loadSearch(true);
  }

  function openRemoteSheet(open) {
    $('remoteSheet').classList.toggle('hidden', !open);
    if (!open && $('remoteSheetPanel')) {
      $('remoteSheetPanel').scrollTop = 0;
    }
  }

  function closeQrShareSheet() {
    $('qrShareSheet').classList.add('hidden');
  }

  async function openQrShareSheet() {
    $('qrShareSheet').classList.remove('hidden');
    const img = $('shareQrImg');
    const loading = $('shareQrLoading');
    img.classList.add('hidden');
    loading.textContent = '正在產生 QR Code…';
    loading.classList.remove('hidden');
    try {
      const [shareInfo, qrResp] = await Promise.all([
        api('/api/v1/share'),
        fetch('/api/v1/qr.png', { headers: authHeaders() })
      ]);
      shareUrlText = shareInfo?.url || location.origin;
      $('shareQrUrl').textContent = shareUrlText;
      $('shareQrPinHint').classList.toggle('hidden', !shareInfo?.pinRequired);
      if (!qrResp.ok) throw new Error('無法載入 QR Code');
      const blob = await qrResp.blob();
      if (shareQrObjectUrl) {
        URL.revokeObjectURL(shareQrObjectUrl);
        shareQrObjectUrl = null;
      }
      shareQrObjectUrl = URL.createObjectURL(blob);
      img.src = shareQrObjectUrl;
      img.classList.remove('hidden');
      loading.classList.add('hidden');
    } catch (e) {
      shareUrlText = location.origin;
      $('shareQrUrl').textContent = shareUrlText;
      loading.textContent = e?.message || '無法產生 QR Code';
      loading.classList.remove('hidden');
    }
  }

  async function copyShareUrl() {
    const text = shareUrlText || location.origin;
    try {
      if (navigator.clipboard && navigator.clipboard.writeText) {
        await navigator.clipboard.writeText(text);
        toast('已複製點歌網址');
        return;
      }
    } catch (_) {}
    try {
      const ta = document.createElement('textarea');
      ta.value = text;
      ta.setAttribute('readonly', '');
      ta.style.position = 'fixed';
      ta.style.opacity = '0';
      document.body.appendChild(ta);
      ta.select();
      const ok = document.execCommand('copy');
      document.body.removeChild(ta);
      toast(ok ? '已複製點歌網址' : '請長按上方網址手動複製');
    } catch (_) {
      toast('請長按上方網址手動複製');
    }
  }

  function syncRequesterUi() {
    $('requesterName').value = requesterName;
    $('clearRequester').classList.toggle('hidden', !requesterName);
    $('requesterPillLabel').textContent = requesterName || '未署名';
    $('requesterToggleBtn').classList.toggle('has-name', !!requesterName);
  }

  function setRequesterDrawer(open) {
    requesterOpen = open;
    $('requesterDrawer').classList.toggle('hidden', !open);
    $('requesterToggleBtn').setAttribute('aria-expanded', String(open));
    if (open) {
      setTimeout(() => { try { $('requesterName').focus(); } catch (_) {} }, 30);
    }
  }

  // ===== 自動捲動載入更多（減少單手點擊分頁按鈕） =====
  function setupInfiniteScroll() {
    if (typeof IntersectionObserver !== 'function') return;
    const triggerMap = new Map([
      [$('more'), () => { if (!searchLoading) { searchPage++; loadSearch(false); } }],
      [$('moreArtistSongs'), () => { if (!artistSongsLoading) { artistSongsPage++; loadArtistSongs(false); } }],
      [$('moreCharts'), () => { if (!chartsLoading) { chartPage++; loadCharts(false); } }],
      [$('moreFavorites'), () => { if (!favLoading) { favPage++; loadFavorites(false); } }],
      [$('loadMoreArtists'), () => { if (!artistLoading) loadArtists(false, false); }]
    ]);
    const observer = new IntersectionObserver((entries) => {
      entries.forEach((entry) => {
        if (entry.isIntersecting && !entry.target.classList.contains('hidden')) {
          const fn = triggerMap.get(entry.target);
          if (fn) fn();
        }
      });
    }, { rootMargin: '220px 0px' });
    triggerMap.forEach((_, btn) => { if (btn) observer.observe(btn); });
  }

  // ===== 統一事件代理 =====
  document.addEventListener('click', async (e) => {
    const navBtn = e.target.closest('[data-tab]');
    if (navBtn) {
      switchTab(navBtn.dataset.tab);
      return;
    }

    const sourceTabBtn = e.target.closest('[data-search-source]');
    if (sourceTabBtn) {
      switchSearchSource(sourceTabBtn.dataset.searchSource);
      return;
    }

    const jumpYtBtn = e.target.closest('[data-jump-yt]');
    if (jumpYtBtn) {
      switchSearchSource('youtube', jumpYtBtn.dataset.jumpYt || '');
      return;
    }

    const ytSuffixBtn = e.target.closest('[data-yt-suffix]');
    if (ytSuffixBtn) {
      const suffix = ytSuffixBtn.dataset.ytSuffix;
      const input = $('ytSearch');
      const cur = input.value.trim();
      if (!cur) {
        input.value = `${suffix} `;
        $('clearYtSearch').classList.remove('hidden');
        try { input.focus(); } catch (_) {}
      } else {
        if (!cur.toLowerCase().includes(suffix.toLowerCase())) {
          input.value = `${cur} ${suffix}`;
        }
        loadYouTubeSearch(true);
      }
      return;
    }

    const ytAddBtn = e.target.closest('[data-yt-add]');
    if (ytAddBtn) {
      const vid = ytAddBtn.dataset.ytAdd;
      const item = ytItemCache.get(vid);
      if (!item || item.isLive) return;
      haptic(15);
      ytAddBtn.disabled = true;
      try {
        const body = {
          videoId: item.videoId,
          title: item.title,
          uploader: item.uploader,
          durationMs: item.durationMs
        };
        if (requesterName) body.requestedBy = requesterName;
        await api('/api/v1/youtube/queue', { method: 'POST', body: JSON.stringify(body) });
        flashOrderButton(ytAddBtn, '✓ 已點');
        toast('已將 YouTube 歌曲加入待播清單');
        await refreshQueueIfSocketClosed();
      } catch (err) {
        toast(err.message);
      } finally {
        ytAddBtn.disabled = false;
      }
      return;
    }

    const ytInsertBtn = e.target.closest('[data-yt-insert]');
    if (ytInsertBtn) {
      const vid = ytInsertBtn.dataset.ytInsert;
      const item = ytItemCache.get(vid);
      if (!item || item.isLive) return;
      haptic(18);
      ytInsertBtn.disabled = true;
      try {
        const body = {
          videoId: item.videoId,
          title: item.title,
          uploader: item.uploader,
          durationMs: item.durationMs,
          insertFirst: true
        };
        if (requesterName) body.requestedBy = requesterName;
        await api('/api/v1/youtube/queue', { method: 'POST', body: JSON.stringify(body) });
        flashOrderButton(ytInsertBtn, '⚡ 已插');
        toast('已將 YouTube 歌曲插播至下一首');
        await refreshQueueIfSocketClosed();
      } catch (err) {
        toast(err.message);
      } finally {
        ytInsertBtn.disabled = false;
      }
      return;
    }

    const cmdBtn = e.target.closest('[data-command]');
    if (cmdBtn) {
      haptic();
      const val = cmdBtn.dataset.value !== undefined ? Number(cmdBtn.dataset.value) : undefined;
      await command(cmdBtn.dataset.command, val);
      return;
    }

    const vocalSetBtn = e.target.closest('[data-vocal-set]');
    if (vocalSetBtn) {
      if (vocalSetBtn.disabled) return;
      haptic();
      await command('vocal', Number(vocalSetBtn.dataset.vocalSet));
      return;
    }

    const playModeSetBtn = e.target.closest('[data-playmode-set]');
    if (playModeSetBtn) {
      haptic();
      await command('playbackMode', Number(playModeSetBtn.dataset.playmodeSet));
      return;
    }

    const songChBtn = e.target.closest('[data-song-channel]');
    if (songChBtn) {
      if (songChBtn.disabled) return;
      haptic(14);
      const val = Number(songChBtn.dataset.songChannel);
      if (await command('songChannelMap', val)) {
        const msg = val === 2
          ? '已設為「立體聲」（切伴唱自動消人聲，已記住此歌）'
          : val === 1
            ? '已設為「左原右伴」（已記住此歌）'
            : '已設為「左伴右原」（已記住此歌）';
        toast(msg);
      }
      return;
    }

    const quickLang = e.target.closest('[data-quick-lang]');
    if (quickLang) {
      const lang = quickLang.dataset.quickLang;
      filterLanguage = filterLanguage === lang ? '' : lang;
      await loadSearch(true);
      return;
    }

    const filterTypeBtn = e.target.closest('[data-filter-type]');
    if (filterTypeBtn) {
      const next = filterTypeBtn.dataset.filterType;
      filterSingerType = filterSingerType === next ? '' : next;
      await loadSearch(true);
      return;
    }

    const filterWordsBtn = e.target.closest('[data-filter-words]');
    if (filterWordsBtn) {
      const next = filterWordsBtn.dataset.filterWords;
      filterWordCount = String(filterWordCount) === next ? '' : next;
      await loadSearch(true);
      return;
    }

    const removeFilterBtn = e.target.closest('[data-remove-filter]');
    if (removeFilterBtn) {
      const key = removeFilterBtn.dataset.removeFilter;
      if (key === 'language') filterLanguage = '';
      else if (key === 'type') filterSingerType = '';
      else if (key === 'words') filterWordCount = '';
      else if (key === 'artist') $('artist').value = '';
      else if (key === 'duet') $('duetOnly').checked = false;
      await loadSearch(true);
      return;
    }

    if (e.target.closest('[data-quick-duet]')) {
      $('duetOnly').checked = !$('duetOnly').checked;
      await loadSearch(true);
      return;
    }
    if (e.target.closest('[data-quick-reset]')) {
      resetSearchFilters();
      return;
    }

    const favListTabBtn = e.target.closest('[data-fav-list-tab]');
    if (favListTabBtn) {
      disarmFavDelete();
      selectedFavListId = favListTabBtn.dataset.favListTab || '';
      renderFavoriteListChips();
      await loadFavorites(true);
      return;
    }

    const openFavManageBtn = e.target.closest('[data-open-fav-manage]');
    if (openFavManageBtn) {
      openFavManageSheet(openFavManageBtn.dataset.openFavManage === 'add');
      return;
    }

    const quickRenameBtn = e.target.closest('[data-quick-rename-fav]');
    if (quickRenameBtn) {
      openFavManageSheet(false, quickRenameBtn.dataset.quickRenameFav);
      return;
    }

    const quickDeleteBtn = e.target.closest('[data-quick-delete-fav]');
    if (quickDeleteBtn) {
      await deletePersonalFavoriteList(quickDeleteBtn.dataset.quickDeleteFav);
      return;
    }

    const pickerToggleBtn = e.target.closest('[data-picker-toggle-list]');
    if (pickerToggleBtn) {
      const listId = pickerToggleBtn.dataset.pickerToggleList;
      haptic();
      if (favPickerSelected.has(listId)) favPickerSelected.delete(listId);
      else favPickerSelected.add(listId);
      renderFavPickerList();
      return;
    }

    const presetBtn = e.target.closest('[data-fav-preset]');
    if (presetBtn) {
      await createPersonalFavoriteList(presetBtn.dataset.favPreset);
      return;
    }

    const manageEditBtn = e.target.closest('[data-manage-edit-list]');
    if (manageEditBtn) {
      const id = manageEditBtn.dataset.manageEditList;
      disarmFavDelete();
      favManageEditingId = favManageEditingId === id ? null : id;
      renderFavManageSheet();
      if (favManageEditingId) {
        const input = Array.from(document.querySelectorAll('[data-rename-input]'))
          .find((el) => el.dataset.renameInput === id);
        if (input) setTimeout(() => { try { input.focus(); input.select(); } catch (_) {} }, 30);
      }
      return;
    }

    const manageSaveRenameBtn = e.target.closest('[data-manage-save-rename]');
    if (manageSaveRenameBtn) {
      const id = manageSaveRenameBtn.dataset.manageSaveRename;
      const input = Array.from(document.querySelectorAll('[data-rename-input]'))
        .find((el) => el.dataset.renameInput === id);
      const newName = (input?.value || '').trim();
      if (!newName) {
        toast('項目名稱不可為空');
        return;
      }
      haptic(14);
      try {
        await api(`/api/v1/favorite-lists/${encodeURIComponent(id)}`, {
          method: 'PATCH',
          body: JSON.stringify({ name: newName })
        });
        favManageEditingId = null;
        await loadFavoriteLists();
        renderFavManageSheet();
        if (activeTab === 'favorites') await loadFavorites(true);
        toast(`已重新命名為「${newName}」`);
      } catch (err) {
        toast(err.message);
      }
      return;
    }

    const manageDeleteBtn = e.target.closest('[data-manage-delete-list]');
    if (manageDeleteBtn) {
      await deletePersonalFavoriteList(manageDeleteBtn.dataset.manageDeleteList);
      return;
    }

    const favBtn = e.target.closest('[data-fav]');
    if (favBtn) {
      const songId = favBtn.dataset.fav;
      const isOn = favBtn.dataset.favOn === '1';
      haptic();
      if (hasCustomFavoriteLists()) {
        openFavPicker(songId);
        return;
      }
      try {
        if (isOn) {
          const res = await api(`/api/v1/favorites/${encodeURIComponent(songId)}`, { method: 'DELETE' });
          syncSongFavButtons(songId, res.favoriteListIds || []);
          toast('已取消收藏');
        } else {
          const res = await api('/api/v1/favorites', { method: 'POST', body: JSON.stringify({ songId }) });
          syncSongFavButtons(songId, res.favoriteListIds || ['default']);
          toast('已加入收藏');
        }
        await loadFavoriteLists();
        if (activeTab === 'favorites') await loadFavorites(true);
      } catch (err) {
        toast(err.message);
      }
      return;
    }

    const addBtn = e.target.closest('[data-add]');
    if (addBtn) {
      if (addBtn.dataset.busy === '1') return;
      addBtn.dataset.busy = '1';
      addBtn.disabled = true;
      const add = addBtn.dataset.add;
      haptic(15);
      try {
        const body = { songId: add };
        if (requesterName) body.requestedBy = requesterName;
        await api('/api/v1/queue', { method: 'POST', body: JSON.stringify(body) });
        flashOrderButton(addBtn, '✓ 已點');
        toast('已加入待播清單');
        await refreshQueueIfSocketClosed();
      } catch (err) {
        toast(err.message);
      } finally {
        addBtn.dataset.busy = '0';
        addBtn.disabled = false;
      }
      return;
    }

    const insertBtn = e.target.closest('[data-insert]');
    if (insertBtn) {
      if (insertBtn.dataset.busy === '1') return;
      insertBtn.dataset.busy = '1';
      insertBtn.disabled = true;
      const insert = insertBtn.dataset.insert;
      haptic(18);
      try {
        const body = { songId: insert, insertFirst: true };
        if (requesterName) body.requestedBy = requesterName;
        await api('/api/v1/queue', { method: 'POST', body: JSON.stringify(body) });
        flashOrderButton(insertBtn, '⚡ 已插');
        toast('已插播至下一首');
        await refreshQueueIfSocketClosed();
      } catch (err) {
        toast(err.message);
      } finally {
        insertBtn.dataset.busy = '0';
        insertBtn.disabled = false;
      }
      return;
    }

    const removeBtn = e.target.closest('[data-remove]');
    if (removeBtn) {
      const removeId = removeBtn.dataset.remove;
      const idx = latestQueue.findIndex((x) => x.id === removeId);
      const removed = idx >= 0 ? latestQueue[idx] : null;
      haptic(14);
      try {
        await api(`/api/v1/queue/${encodeURIComponent(removeId)}`, { method: 'DELETE' });
        await refreshQueueIfSocketClosed();
        if (removed?.song?.id) {
          toast(`已移除《${removed.song.title}》`, {
            duration: 4500,
            actionLabel: '復原',
            onAction: async () => {
              try {
                const body = { songId: removed.song.id, insertFirst: idx === 0 };
                if (removed.requestedBy) body.requestedBy = removed.requestedBy;
                const res = await api('/api/v1/queue', { method: 'POST', body: JSON.stringify(body) });
                if (res?.entryId && idx > 0) {
                  try {
                    await api(`/api/v1/queue/${encodeURIComponent(res.entryId)}/position`, {
                      method: 'PATCH',
                      body: JSON.stringify({ position: idx })
                    });
                  } catch (_) {
                    // 若此時歌機待機而直接開始播放該曲，不需顯示位置調整錯誤
                  }
                }
                await refreshQueueIfSocketClosed();
                toast(`已還原《${removed.song.title}》`);
              } catch (undoErr) {
                toast(undoErr.message);
              }
            }
          });
        }
      } catch (err) { toast(err.message); }
      return;
    }

    const qKeyBtn = e.target.closest('[data-queue-key]');
    if (qKeyBtn) {
      haptic();
      openQueueKeySheet(qKeyBtn.dataset.queueKey);
      return;
    }

    const qkPresetBtn = e.target.closest('[data-qk-preset]');
    if (qkPresetBtn) {
      haptic();
      await applyQueueEntryKey(Number(qkPresetBtn.dataset.qkPreset));
      return;
    }

    const move = e.target.closest('[data-move]');
    if (move) {
      haptic();
      try {
        await api(`/api/v1/queue/${encodeURIComponent(move.dataset.move)}/position`, {
          method: 'PATCH',
          body: JSON.stringify({ position: Number(move.dataset.position) })
        });
        await refreshQueueIfSocketClosed();
      } catch (err) { toast(err.message); }
      return;
    }

    const artistTypeBtn = e.target.closest('[data-artist-type]');
    if (artistTypeBtn) {
      artistType = artistTypeBtn.dataset.artistType;
      document.querySelectorAll('[data-artist-type]').forEach((b) => b.classList.toggle('active', b === artistTypeBtn));
      await loadArtists(true, !!$('artistSearch').value.trim());
      return;
    }

    const pickedArtist = e.target.closest('[data-pick-artist]')?.dataset.pickArtist;
    if (pickedArtist) {
      await openArtistDetail(pickedArtist);
      return;
    }

    const chartBtn = e.target.closest('[data-chart]');
    if (chartBtn) {
      chartMode = chartBtn.dataset.chart;
      document.querySelectorAll('[data-chart]').forEach((b) => b.classList.toggle('active', b === chartBtn));
      await loadCharts(true);
      return;
    }

    const dpadBtn = e.target.closest('[data-dpad]');
    if (dpadBtn) {
      haptic();
      try {
        await api('/api/v1/tv/dpad', {
          method: 'POST',
          body: JSON.stringify({ key: dpadBtn.dataset.dpad })
        });
      } catch (err) {
        toast(err.message);
      }
      return;
    }
  });

  // 拇指快控列 1 鍵切換原／伴唱
  $('dockVocalBtn').addEventListener('click', toggleVocalMode);

  // 遙控抽屜頂部狀態膠囊快捷互動（點擊直接切換或歸零）
  $('modeDisplay').addEventListener('click', toggleVocalMode);
  $('keyDisplay').addEventListener('click', async () => {
    if (Number(latestState.keySemitones || 0) === 0) return;
    haptic();
    if (await command('key', 0)) toast('已歸零為原調');
  });
  $('playModeDisplay').addEventListener('click', async () => {
    haptic();
    const isLoop = latestState.playbackMode === 'LOOP_SINGLE';
    await command('playbackMode', isLoop ? 0 : 1);
  });
  $('channelDisplay').addEventListener('click', async () => {
    if ($('channelDisplay').disabled) return;
    haptic();
    if (await command('songChannelMap')) {
      toast('已切換歌曲聲道類型並記住此歌');
    }
  });
  $('volumeDisplay').addEventListener('click', () => {
    haptic();
    toggleMute();
  });
  $('resetAllRemoteBtn').addEventListener('click', resetAllRemoteDefaults);

  // 清空待播：改為原地兩段式按鈕確認（無刺眼系統彈窗，單手原位完成）
  $('clearQueueBtn').addEventListener('click', async () => {
    if (!latestQueue.length) return;
    if (!clearQueueArmed) {
      clearQueueArmed = true;
      $('clearQueueBtn').textContent = `再點確認清空 (${latestQueue.length}首)`;
      $('clearQueueBtn').classList.add('danger-confirming');
      clearTimeout(clearQueueArmTimer);
      clearQueueArmTimer = setTimeout(disarmClearQueue, 4000);
      return;
    }
    disarmClearQueue();
    haptic(22);
    try {
      await api('/api/v1/queue', { method: 'DELETE' });
      toast('已清空待播清單');
      await refreshQueueIfSocketClosed();
    } catch (err) {
      toast(err.message);
    }
  });

  $('muteToggleBtn').addEventListener('click', () => {
    haptic();
    toggleMute();
  });

  $('toggleDpadBtn').addEventListener('click', () => {
    dpadOpen = !dpadOpen;
    $('remoteDpadBox').classList.toggle('hidden', !dpadOpen);
    $('toggleDpadBtn').textContent = dpadOpen ? '收合方向鍵' : '展開方向鍵';
    $('toggleDpadBtn').classList.toggle('active', dpadOpen);
  });

  // 遙控抽屜開關
  $('openRemoteBtn').addEventListener('click', () => openRemoteSheet(true));
  $('nowBarInfo').addEventListener('click', () => openRemoteSheet(true));
  $('closeRemoteBtn').addEventListener('click', () => openRemoteSheet(false));
  $('remoteDoneBottomBtn').addEventListener('click', () => openRemoteSheet(false));
  $('remoteSheet').addEventListener('click', (e) => {
    if (e.target === $('remoteSheet')) openRemoteSheet(false);
  });
  document.addEventListener('keydown', (e) => {
    if (e.key === 'Escape') {
      openRemoteSheet(false);
      setRequesterDrawer(false);
      closeFavPicker();
      closeFavManageSheet();
      closeQrShareSheet();
      closeQueueKeySheet();
    }
  });

  // 搜尋與篩選綁定
  $('toggleFilters').addEventListener('click', () => {
    filtersOpen = !filtersOpen;
    $('filtersBox').classList.toggle('hidden', !filtersOpen);
    updateFilterToggleLabel();
    if (filtersOpen && !allArtistsCache.length) {
      preloadAllArtists();
    }
  });
  $('resetFilters').addEventListener('click', resetSearchFilters);
  $('jumpToArtistsBtn').addEventListener('click', () => {
    filtersOpen = false;
    $('filtersBox').classList.add('hidden');
    updateFilterToggleLabel();
    switchTab('artists');
  });
  $('search').addEventListener('input', () => {
    clearTimeout(searchTimer);
    searchTimer = setTimeout(() => loadSearch(true), 240);
  });
  $('clearSearch').addEventListener('click', () => {
    $('search').value = '';
    loadSearch(true);
  });
  $('artist').addEventListener('change', () => loadSearch(true));
  $('duetOnly').addEventListener('change', () => loadSearch(true));
  $('more').addEventListener('click', () => { searchPage++; loadSearch(false); });

  // YouTube 搜尋綁定（避免每打一字就打外部 API，改以搜尋按鈕或 Enter 觸發）
  $('ytSearchBtn').addEventListener('click', () => loadYouTubeSearch(true));
  $('ytSearch').addEventListener('input', () => {
    $('clearYtSearch').classList.toggle('hidden', !$('ytSearch').value.trim());
  });
  $('ytSearch').addEventListener('keydown', (e) => {
    if (e.key === 'Enter') {
      e.preventDefault();
      $('ytSearch').blur();
      loadYouTubeSearch(true);
    }
  });
  $('clearYtSearch').addEventListener('click', () => {
    $('ytSearch').value = '';
    $('clearYtSearch').classList.add('hidden');
    ytNextPage = null;
    $('ytMore').classList.add('hidden');
    $('ytResults').innerHTML = '<div class="empty">輸入歌名或貼上 YouTube 連結後點擊「搜尋」即可線上點歌。</div>';
    try { $('ytSearch').focus(); } catch (_) {}
  });
  $('ytMore').addEventListener('click', () => loadYouTubeSearch(false));

  // 歌手瀏覽綁定
  $('artistSearch').addEventListener('input', () => {
    clearTimeout(artistSearchTimer);
    artistSearchTimer = setTimeout(() => {
      const q = $('artistSearch').value.trim();
      if (q && artistHasMore && !artistLoading) {
        loadArtists(false, true);
      } else {
        renderArtistGrid();
      }
    }, 180);
  });
  $('clearArtistSearch').addEventListener('click', () => {
    $('artistSearch').value = '';
    renderArtistGrid();
  });
  $('loadMoreArtists').addEventListener('click', () => loadArtists(false, false));
  $('backToArtists').addEventListener('click', backToArtistList);
  $('artistSongSearch').addEventListener('input', () => {
    clearTimeout(artistSongsTimer);
    artistSongsTimer = setTimeout(() => loadArtistSongs(true), 220);
  });
  $('clearArtistSongSearch').addEventListener('click', () => {
    $('artistSongSearch').value = '';
    loadArtistSongs(true);
  });
  $('moreArtistSongs').addEventListener('click', () => { artistSongsPage++; loadArtistSongs(false); });

  // 排行與收藏綁定
  $('moreCharts').addEventListener('click', () => { chartPage++; loadCharts(false); });
  $('moreFavorites').addEventListener('click', () => { favPage++; loadFavorites(false); });
  $('refreshFavorites').addEventListener('click', () => loadFavoriteLists().then(() => loadFavorites(true)).catch((e) => toast(e.message)));
  $('manageFavListsBtn').addEventListener('click', () => openFavManageSheet(false));

  // 收藏抽屜綁定
  $('closeQueueKeyBtn').addEventListener('click', closeQueueKeySheet);
  $('queueKeyDoneBtn').addEventListener('click', closeQueueKeySheet);
  $('queueKeySheet').addEventListener('click', (e) => { if (e.target === $('queueKeySheet')) closeQueueKeySheet(); });
  $('queueKeyDownBtn').addEventListener('click', () => { haptic(); applyQueueEntryKey(activeQueueKeyValue - 1); });
  $('queueKeyUpBtn').addEventListener('click', () => { haptic(); applyQueueEntryKey(activeQueueKeyValue + 1); });
  $('queueKeySaveBtn').addEventListener('click', () => { haptic(); saveSongPreferredKey(activeQueueKeySongId, activeQueueKeyValue, activeQueueKeySongTitle); });
  $('queueKeyClearBtn').addEventListener('click', () => { haptic(); saveSongPreferredKey(activeQueueKeySongId, null, activeQueueKeySongTitle); });
  $('remoteKeySaveBtn').addEventListener('click', () => {
    const t = latestState.currentTrack;
    if (!t || latestState.publicPlayback) return;
    haptic();
    saveSongPreferredKey(t.id, Number(latestState.keySemitones || 0), t.title);
  });
  $('remoteKeyClearBtn').addEventListener('click', () => {
    const t = latestState.currentTrack;
    if (!t || latestState.publicPlayback) return;
    haptic();
    saveSongPreferredKey(t.id, null, t.title);
  });

  $('closeFavPickerBtn').addEventListener('click', closeFavPicker);
  $('cancelFavPickerBtn').addEventListener('click', closeFavPicker);
  $('saveFavPickerBtn').addEventListener('click', saveFavPickerSelection);
  $('favPickerSheet').addEventListener('click', (e) => { if (e.target === $('favPickerSheet')) closeFavPicker(); });
  $('favPickerAddListBtn').addEventListener('click', async () => {
    const created = await createPersonalFavoriteList($('favPickerNewName').value, { selectInPicker: true });
    if (created) $('favPickerNewName').value = '';
  });
  $('favPickerNewName').addEventListener('keydown', async (e) => {
    if (e.key === 'Enter') {
      e.preventDefault();
      const created = await createPersonalFavoriteList($('favPickerNewName').value, { selectInPicker: true });
      if (created) $('favPickerNewName').value = '';
    }
  });

  $('closeFavManageBtn').addEventListener('click', closeFavManageSheet);
  $('favManageSheet').addEventListener('click', (e) => { if (e.target === $('favManageSheet')) closeFavManageSheet(); });
  $('favManageAddBtn').addEventListener('click', async () => {
    const created = await createPersonalFavoriteList($('favManageNewName').value);
    if (created) $('favManageNewName').value = '';
  });
  $('favManageNewName').addEventListener('keydown', async (e) => {
    if (e.key === 'Enter') {
      e.preventDefault();
      const created = await createPersonalFavoriteList($('favManageNewName').value);
      if (created) $('favManageNewName').value = '';
    }
  });

  // QR Code 分享抽屜綁定
  $('shareQrBtn').addEventListener('click', openQrShareSheet);
  $('closeQrShareBtn').addEventListener('click', closeQrShareSheet);
  $('qrShareSheet').addEventListener('click', (e) => { if (e.target === $('qrShareSheet')) closeQrShareSheet(); });
  $('copyShareUrlBtn').addEventListener('click', copyShareUrl);

  // 折疊式點歌稱呼設定
  syncRequesterUi();
  $('requesterToggleBtn').addEventListener('click', () => setRequesterDrawer(!requesterOpen));
  $('doneRequester').addEventListener('click', () => setRequesterDrawer(false));
  $('requesterName').addEventListener('input', () => {
    requesterName = $('requesterName').value.trim().slice(0, 24);
    if (requesterName) storageSet('ktv_requester', requesterName);
    else storageRemove('ktv_requester');
    $('clearRequester').classList.toggle('hidden', !requesterName);
    $('requesterPillLabel').textContent = requesterName || '未署名';
    $('requesterToggleBtn').classList.toggle('has-name', !!requesterName);
  });
  $('requesterName').addEventListener('keydown', (e) => {
    if (e.key === 'Enter') setRequesterDrawer(false);
  });
  $('clearRequester').addEventListener('click', () => {
    requesterName = '';
    storageRemove('ktv_requester');
    syncRequesterUi();
  });

  // PIN 輸入滿 4 位自動送出驗證（減少點擊「連線」步驟）
  $('login').addEventListener('click', login);
  $('pin').addEventListener('input', () => {
    const digits = $('pin').value.replace(/\D/g, '').slice(0, 4);
    if ($('pin').value !== digits) $('pin').value = digits;
    if (digits.length === 4) {
      login();
    }
  });
  $('pin').addEventListener('keydown', (e) => { if (e.key === 'Enter') login(); });
  $('reconnect').addEventListener('click', () => { refreshAll().then(connectSocket).catch((e) => toast(e.message)); });
  $('retryConnect').addEventListener('click', () => { refreshAll().then(connectSocket).catch((e) => toast(e.message)); });

  // 音量與進度條拖曳（隔離觸控與滑動，並避免未經使用者觸碰的意外跳播）
  const volSlider = $('volume');
  const stopRangePropagation = (e) => { e.stopPropagation(); };
  ['pointerdown', 'pointermove', 'touchstart', 'touchmove'].forEach((evName) => {
    volSlider.addEventListener(evName, stopRangePropagation, { passive: true });
  });
  ['pointerup', 'pointercancel', 'touchend', 'touchcancel', 'blur'].forEach((evName) => {
    volSlider.addEventListener(evName, () => {
      setTimeout(() => { volumeDragging = false; }, 0);
    }, { passive: true });
  });
  volSlider.addEventListener('input', (e) => {
    e.stopPropagation();
    volumeDragging = true;
    const maxVol = latestState.maxAppVolume ?? 100;
    const val = Number(volSlider.value);
    setStateTag(
      $('volStateBadge'),
      val === 0 ? '● 已靜音 (0%)' : (maxVol < 100 ? `${val}% / 上限 ${maxVol}%` : `${val}%`),
      val === 0 ? 'st-danger' : 'st-default'
    );
    setStatusPill(
      $('volumeDisplay'),
      val === 0 ? '● 已靜音' : `音量 ${val}%`,
      val === 0 ? 'st-danger' : 'st-default'
    );
  });
  volSlider.addEventListener('change', (e) => {
    e.stopPropagation();
    volumeDragging = false;
    command('volume', Number(e.target.value));
  });
  $('sysVolDown').addEventListener('click', async () => {
    const step = Number(latestState.systemVolumeMax || 100) >= 50 ? 5 : 1;
    const next = Math.max(0, Number(latestState.systemVolume || 0) - step);
    try { await api('/api/v1/player/system-volume', { method: 'POST', body: JSON.stringify({ value: next }) }); } catch (e) { toast(e.message); }
  });
  $('sysVolUp').addEventListener('click', async () => {
    const max = Number(latestState.systemVolumeMax || 0);
    const step = max >= 50 ? 5 : 1;
    const next = Math.min(max, Number(latestState.systemVolume || 0) + step);
    try { await api('/api/v1/player/system-volume', { method: 'POST', body: JSON.stringify({ value: next }) }); } catch (e) { toast(e.message); }
  });

  const seekSlider = $('seekBar');
  let seekCancelTimer = 0;
  const armSeekByUser = (e) => {
    e.stopPropagation();
    clearTimeout(seekCancelTimer);
    seekArmedByUser = true;
  };
  seekSlider.addEventListener('pointerdown', armSeekByUser, { passive: true });
  seekSlider.addEventListener('touchstart', armSeekByUser, { passive: true });
  seekSlider.addEventListener('mousedown', armSeekByUser);
  seekSlider.addEventListener('keydown', armSeekByUser);
  ['pointermove', 'touchmove'].forEach((evName) => {
    seekSlider.addEventListener(evName, stopRangePropagation, { passive: true });
  });
  ['pointercancel', 'touchcancel'].forEach((evName) => {
    seekSlider.addEventListener(evName, () => {
      clearTimeout(seekCancelTimer);
      seekCancelTimer = setTimeout(() => {
        seekDragging = false;
        seekArmedByUser = false;
      }, 150);
    }, { passive: true });
  });
  seekSlider.addEventListener('input', (e) => {
    e.stopPropagation();
    clearTimeout(seekCancelTimer);
    if (!seekArmedByUser) return;
    seekDragging = true;
    const dur = Number(latestState.durationMs || 0);
    const previewMs = Math.round((Number(seekSlider.value) / 1000) * dur);
    $('posTime').textContent = fmtTime(previewMs);
  });
  seekSlider.addEventListener('change', async (e) => {
    e.stopPropagation();
    clearTimeout(seekCancelTimer);
    if (!seekArmedByUser) {
      seekDragging = false;
      return;
    }
    const dur = Number(latestState.durationMs || 0);
    const targetMs = Math.round((Number(seekSlider.value) / 1000) * dur);
    seekDragging = false;
    seekArmedByUser = false;
    if (dur > 0) {
      await command('seek', targetMs);
    }
  });

  // 平滑每秒進度更新（未拖曳時同步更新抽屜與拇指進度細條）
  setInterval(() => {
    if (!seekDragging && latestState.isPlaying && latestState.durationMs > 0) {
      latestState.positionMs = Math.min(latestState.durationMs, (latestState.positionMs || 0) + 1000);
      $('posTime').textContent = fmtTime(latestState.positionMs);
      const pct = Math.min(100, Math.max(0, (latestState.positionMs / latestState.durationMs) * 100));
      $('seekBar').value = String(Math.round(pct * 10));
      $('dockProgressFill').style.width = `${pct.toFixed(1)}%`;
    }
  }, 1000);

  setupInfiniteScroll();

  document.addEventListener('visibilitychange', () => {
    if (document.hidden) return;
    if (pinRequired && !token) return;
    const stale = !ws || ws.readyState === WebSocket.CLOSED || (Date.now() - wsLastActivityAt > 30_000);
    if (stale) {
      wsRetryCount = 0;
      connectSocket();
    }
    api('/api/v1/state').then(renderState).catch(() => {});
    refreshQueue().catch(() => {});
  });

  window.addEventListener('online', () => {
    if (pinRequired && !token) return;
    wsRetryCount = 0;
    connectSocket();
    api('/api/v1/state').then(renderState).catch(() => {});
    refreshQueue().catch(() => {});
  });

  api('/api/v1/info').then((info) => {
    pinRequired = info.pinRequired;
    showPin();
    if (!pinRequired || token) {
      connectSocket();
      refreshAll(true).catch((e) => toast(e.message));
    } else {
      setConnStatus('請輸入包廂 PIN 連線', 'conn-warn');
    }
  }).catch((e) => toast(e.message));
})();
