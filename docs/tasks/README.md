# 任務交接文件

每個需求一個資料夾：`docs/tasks/<YYYYMMDD>-<英文小寫代號>/`，由 `/feature` 流程建立。
SD、DEV、QA 三個 agent 之間不直接對話，全靠這幾份文件交接。

| 檔案 | 誰寫 | 什麼時候 |
|---|---|---|
| `spec.md` | SD | 一開始；DEV 有疑問時 SD 更新 |
| `dev-notes.md` | DEV | 實作完成；每次修正都補一筆 |
| `qa-report.md` | 主 session（內容是 QA 的回覆） | 每輪驗證附加一段 |
| `acceptance.md` | SD | QA 通過後的最終驗收 |

---

## spec.md 格式

```markdown
# <需求名稱>

## 背景與目的
<為什麼要做，解決什麼問題>

## 需求
<要做什麼，條列>

## 範圍外
<明確不做的事>

## 驗收條件
- AC-1：<輸入/情境> → <預期結果，含具體數字或訊息格式>
- AC-2：…

## 影響範圍
- 類別：<例：service/CheapZone、task/CheapZoneScheduler>
- 設定：<application.yml 新增/修改的參數>
- 訊息與報表：<Telegram 訊息、Excel 欄位的變化>
- 文件：<TRADING_GUIDE.md 要改的章節>

## 待確認問題
- Q1：<問題>（建議：<SD 建議的做法>）

## 變更紀錄
- <YYYY-MM-DD> 初版
```

## dev-notes.md 格式

```markdown
# 開發紀錄：<需求名稱>

## 改動檔案
- `<路徑>`：<改了什麼>

## AC 對照
- AC-1：<實作位置> ｜ 測試：<測試類別#方法>

## 設計取捨
<為什麼這樣做，有哪些替代方案沒採用>

## 測試結果
<通過數 / 總數>

## 修正紀錄
- 第 N 輪：<修了 QA 指出的什麼>
```

## qa-report.md 格式

每輪一段，舊的不刪：

```markdown
## 第 1 輪（FAIL）
<QA 的完整回覆>

## 第 2 輪（PASS）
<QA 的完整回覆>
```

## acceptance.md 格式

```markdown
# 驗收：<需求名稱>

- AC-1：✅ <依據>
- AC-2：✅ <依據>
- TRADING_GUIDE.md 同步：✅ <章節>

<結論與備註>

RESULT: ACCEPT
```
