# 走唱 zouchang-ktv — Windows 10 / 11 家庭 KTV 點歌系統

> 走到哪，唱到哪 · 目前版本：`v1.2.0`

專為 **Windows 10 / Windows 11（64 位元）** 打造的桌面家庭 KTV 點歌軟體，採用 **Kotlin (JVM 17) + Swing 深色卡片式舞台介面 + `libmpv`**，並搭配獨立的曲庫管理工具 **`SongMgr.exe`** 與手機瀏覽器區網點歌遙控網頁（`API v1`）。

---

## 主要功能

- **固定 `1024×768` 無邊框卡片式點歌介面**：
  - 專為雙螢幕點歌副螢幕尺寸最佳化，頂部列可直接拖曳移動視窗（含「走唱」文字 Logo、首頁／搜尋／已點／歷史／本機／YouTube／雙螢幕／設定／最小化／關閉）。
  - 內建離線 **Noto Sans TC**（Regular / Bold / Black）字型，離線環境也能清晰顯示。
  - 首頁採 8 張分類卡片（編號、歌手、語系、字數、對唱、新歌、熱門、收藏）＋右側舞台預覽與即時待播清單。
  - **情境式虛擬鍵盤**：編號點歌僅顯示純數字鍵盤；搜尋與 YouTube 提供注音／英文／數字鍵盤；直接瀏覽歌手、語系等分類時不顯示鍵盤，把空間留給歌單。
  - 底部播控列與全螢幕 OSD 維持一致風格，升降調、音量與聲道控制採深色氣泡彈窗操作。

- **影音格式與專業 KTV 音訊控制（`libmpv` + FFmpeg）**：
  - 支援 `.mp4`、`.mkv`、`.mpg`、`.mpeg`、`.dat` (VCD)、`.vob` (DVD)、`.avi`、`.ts`、`.flv`、`.wmv`、純音訊檔、外掛伴唱音軌與側掛同步字幕（`.lrc` / `.srt` / `.ass`）。
  - 即時切換 **原唱 / 伴唱**（自動對應多音軌 `aid`、外掛伴唱音軌或左右聲道分離）。
  - 即時 **帶限中央消人聲** 與 **無縫升降調（`-6 ～ +6` 半音，含女調 `+3` / 原調 `0` / 男調 `-3`）**。
  - 背景自動抽樣偵測左右聲道／立體聲，並支援每首歌永久記憶聲道設定。
  - KTV 音量控制（含靜音恢復與上限保護），可指定 Windows 音訊輸出裝置（如 HDMI 擴大機或特定音效卡）。

- **待播清單預先升降調 ＋ 歌曲手動記憶升降調**：
  - 首頁右側待播清單、頂部「**已點**」全頁清單與手機遙控器待播列，每首皆可預先設定播放調性（未調整顯示 **`原調`**，有設定顯示 **`+2` / `-3`**）。
  - 底部控制列、全螢幕 OSD、待播調性彈窗及手機遙控器皆提供 **「記住此歌調性」／「清除記憶」**；已記憶調性的歌曲（含本機與 YouTube）下次加入待播時會自動帶出並顯示於清單列，單次在待播清單調整不會覆蓋長期記憶。

- **單螢幕 & 雙螢幕延伸舞台**：
  - **單螢幕模式**：點擊畫面或閒置可自動進入全螢幕（滑鼠移動或按鍵喚醒 OSD 播控列）。
  - **雙螢幕延伸模式**：主螢幕專注點歌、搜尋與管理待播清單；副螢幕／電視全螢幕輸出純淨 MV 與字幕，並支援閒置自動公播。

- **手機區網掃碼點歌 & YouTube 點播**：
  - 內建區網 HTTP / WebSocket 伺服器（預設 Port `8765`，衝突時自動順延探測）與 4 位數 PIN 碼保護。
  - 於「**設定 → 手機遙控**」掃描 QR Code 即可在手機瀏覽器點歌、插播、管理個人收藏清單、預調待播清單升降調、記憶歌曲調性與遙控原伴唱／升降調。
  - 內建免 API Key 的 YouTube 搜尋與貼上網址點播（最高支援 1080p）。

- **獨立曲庫管理（`SongMgr.exe`）與應急 USB 臨時點歌**：
  - 正式加歌、多資料夾曲庫管理、歌曲／歌手資料編輯、去重匯入與資料庫維護皆統一由同目錄下的 **`SongMgr.exe`** 負責。
  - 播放器「**設定 → 系統設定**」另提供**應急 USB 隨身碟臨時掃描**（不寫入本機曲庫，支援拔除 USB 自動移除待播曲目）。

---

## 設定視窗分頁總覽

「設定」視窗分為 **4 個獨立分頁**（採草稿模式，按下「確認儲存並套用」後生效）：

| 分頁 | 內容 |
|---|---|
| **播放與雙螢幕** | 預設播放模式、閒置自動全螢幕、延伸副螢幕選擇、OSD／側掛字幕、YouTube 畫質上限、閒置自動公播 |
| **聲音設定** | 音訊輸出裝置、預設原伴唱／聲道、切歌自動重設調性與人聲、啟動音量策略、音量上限與自動聲道判定 |
| **手機遙控** | 區網 Port（`8765` / `8888` / `9000`）、4 位數 PIN 保護、區網服務網址與掃碼 QR Code |
| **系統設定** | 軟體版本（`v1.2.0`）、Java 與 `libmpv` 狀態、資料目錄、應急 USB 臨時點歌、防火牆指令與清除歷史／收藏工具 |

---

## 快捷鍵一覽

| 按鍵 | 操作 |
|---|---|
| `Space` | 播放 / 暫停（待機時啟動待播下一首） |
| `1` 或 `V` | 切換 原唱 / 伴唱 |
| `2` 或 `N` | 切歌（下一首） |
| `0` 或 `R` | 重唱目前歌曲 |
| `←` / `→` | 快退 15 秒 / 快進 15 秒 |
| `[` / `]` | 降調 `-1` / 升調 `+1` |
| `↑` / `↓` | KTV 音量 `+5%` / `-5%` |
| `F` 或 `F11` | 單螢幕切換全螢幕 |
| `Esc` | 關閉彈出選單 → 退出全螢幕 → 返回上一層畫面 |

---

## 開發啟動、測試與打包免安裝綠色版

### 1. 啟動開發版播放器

會自動檢查並下載 `native\win64\libmpv-2.dll`；若偵測到 `dist\zouchang-ktv\data\ktv.db`，會自動沿用該份既有歌庫資料：

```powershell
powershell -ExecutionPolicy Bypass -File .\scripts\run-dev.ps1
```

### 2. 啟動曲庫管理工具（SongMgr）

```powershell
powershell -ExecutionPolicy Bypass -File .\scripts\run-songmgr.ps1
```

### 3. 執行單元與整合測試

```powershell
.\gradlew.bat test
```

### 4. 打包免安裝綠色版（`dist\zouchang-ktv\`）

```powershell
powershell -ExecutionPolicy Bypass -File .\scripts\build-portable.ps1
```

常用打包參數：
- `-CleanData`：對外發布前清除本機測試用 `data\` 資料庫與設定。
- `-IncludeFfmpeg`：若缺少 `ffmpeg.exe` / `ffprobe.exe`，自動下載並一併打包進 `native\win64\`。

打包完成後，整個 `dist\zouchang-ktv\` 資料夾即可複製到任何 **Windows 10 / 11 (64-bit)** 電腦執行（不需另外安裝 Java）：

```text
dist\zouchang-ktv\
  ├── zouchang-ktv.exe          # 走唱 zouchang-ktv 主程式
  ├── SongMgr.exe               # 曲庫管理工具
  ├── LICENSE.txt               # GPL-3.0 授權文件
  ├── THIRD_PARTY_LICENSES.txt  # 第三方元件授權聲明
  ├── licenses\
  │     └── NotoSansTC-OFL.txt  # Noto Sans TC 字型授權 (SIL OFL 1.1)
  ├── app\                      # 程式與相依 JAR
  ├── runtime\                  # jlink 精簡版 Java 17 執行環境
  ├── native\win64\
  │     └── libmpv-2.dll        # 64-bit libmpv 原生播放引擎（含 -IncludeFfmpeg 時亦附 ffmpeg/ffprobe）
  └── data\                     # 可攜式資料目錄
        ├── ktv.db              # SQLite 曲庫資料庫
        ├── settings.json       # 系統設定
        ├── Songs\              # 預設本機歌曲目錄
        └── Imported\           # 匯入歌曲存放處
```

---

## Windows 防火牆說明（手機掃碼點歌）

首次啟動時若 Windows 跳出防火牆安全性警示，請勾選「**私人網路**」並允許存取；若手機仍無法連線，可至「**設定 → 系統設定**」點擊「**複製 Windows 防火牆放行指令**」，再以系統管理員權限於 PowerShell 執行。

---

## 開源授權與第三方聲明

- 本專案採 **GNU General Public License v3.0 (GPL-3.0)** 開源授權（詳見 [LICENSE](LICENSE)），可免費使用與公開散布。
- 內建字型 **Noto Sans TC**（Regular / Bold / Black）採 **SIL Open Font License 1.1** 授權（詳見 [OFL.txt](src/main/resources/fonts/OFL.txt)）。
- 其餘第三方函式庫與原生元件授權聲明詳見 [THIRD_PARTY_LICENSES.txt](THIRD_PARTY_LICENSES.txt)。
