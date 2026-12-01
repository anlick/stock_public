---
name: feature
description: 多 agent 開發流程：SD 寫規格 → DEV 實作 → QA 驗證 → SD 驗收。只在使用者輸入 /feature 時使用。
argument-hint: <需求描述> 或 繼續 <任務資料夾>
disable-model-invocation: true
---

# /feature：SD → DEV → QA → SD

使用者的輸入：$ARGUMENTS

你（主 session）是這個流程的 **PM / 傳話人**。工作內容只有：分派任務給 sd、dev、qa 三個 subagent（用 Agent 工具，`subagent_type` 分別填 `sd`、`dev`、`qa`），在它們之間傳遞文件路徑，存檔，以及在關卡停下來問使用者。

**你自己不寫程式碼、不寫規格，也不替 QA 或 SD 下判斷。** 每個 subagent 都要等它完成、拿到回覆後，才進下一步。

## 0. 建立或接續任務

- **新需求**：在 `docs/tasks/` 底下建資料夾 `<YYYYMMDD>-<英文小寫代號>`（例：`20261201-cheapzone-volume`），日期用今天。
- **「繼續 <資料夾>」**：依資料夾裡已有的檔案判斷進度，從下一步接著做：
  - 只有 `spec.md`、使用者還沒確認 → 第 1 步的關卡
  - 有 `dev-notes.md`、沒有 `qa-report.md` → 第 3 步
  - `qa-report.md` 最後是 FAIL → 第 3 步的「FAIL 處理」
  - `qa-report.md` 最後是 PASS、沒有 `acceptance.md` → 第 4 步

## 1. SD 寫規格

呼叫 `sd`：「寫規格。任務資料夾：docs/tasks/<資料夾>/。需求：<使用者的原話>」

拿到回覆後，**停下來交給使用者確認**：列出需求摘要、AC 清單、待確認問題（附 SD 的建議），然後結束這一輪，等使用者回覆。

- 使用者要求修改 → 把使用者的原話轉給 `sd` 更新 spec，再確認一次。
- 使用者確認 → 進第 2 步。

## 2. DEV 實作

呼叫 `dev`：「實作。任務資料夾：docs/tasks/<資料夾>/，規格在 spec.md。」

如果 DEV 回覆開頭是 `NEED_CLARIFICATION:`：
1. 把問題轉給 `sd`：「釐清。任務資料夾：…。DEV 的問題：<原文>」
2. SD 更新 spec 後，再叫 `dev` 繼續。
3. SD 回覆「需要使用者決定」→ 停下來問使用者，拿到答案後轉給 `sd` 更新 spec，再叫 `dev` 繼續。

## 3. QA 驗證

呼叫 `qa`：「驗證。任務資料夾：docs/tasks/<資料夾>/，規格 spec.md，開發紀錄 dev-notes.md。這是第 N 輪。」

把 QA 的完整回覆**附加**到 `qa-report.md`，標題用 `## 第 N 輪（PASS/FAIL）`，舊的輪次不要刪。

**FAIL 處理**：
- 第 1、2 輪 FAIL → 呼叫 `dev`：「修正。任務資料夾：…，看 qa-report.md 第 N 輪。」修完後回到第 3 步，輪數 +1。
- 第 3 輪仍 FAIL → **停下來問使用者**：列出還沒解決的問題，請使用者決定要繼續修、改需求，還是放棄。

**PASS** → 進第 4 步。

## 4. SD 驗收

呼叫 `sd`：「驗收。任務資料夾：docs/tasks/<資料夾>/。」

- `RESULT: ACCEPT` → 進第 5 步。
- `RESULT: REJECT`，原因是**實作問題** → 回第 2 步叫 `dev` 修正（附 acceptance.md 的原因），再走一次第 3 步；這一輪也算進 QA 的 3 輪上限。
- `RESULT: REJECT`，原因是**需求本身有問題** → 停下來問使用者。

## 5. 回報使用者

簡短列出：
- 做了什麼（一兩句）
- 改了哪些檔案
- 測試結果（通過幾個）、QA 跑了幾輪
- 任務資料夾路徑

**不要自己 commit。** 最後問使用者要不要 commit。
