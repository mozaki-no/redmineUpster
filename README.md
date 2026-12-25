# redmineUpster

> **使うだけの方（Windows）は [利用者ガイド（docs/USER_GUIDE.md）](./docs/USER_GUIDE.md) を参照してください。** Java・データベースのインストールは不要です。
> **ダウンロード:** [Releases（最新版）](https://github.com/mozaki-no/redmineUpster/releases/latest) の `redmineUpster-windows-<バージョン>.zip` をダウンロードして展開するだけです（GitHub へのログインは不要）。自分でビルドする場合は Windows + JDK 17 以上 + Maven で `powershell -ExecutionPolicy Bypass -File packaging\package-windows.ps1`（下の「配布版のビルド」）。

RedmineのチケットをCSV/Excelから同期するCLIツールです。Excel/CSVの1行がRedmineのチケット1件に対応し、**Excelのチケット一覧とRedmineのチケットを同じ状態に保つ**ことを目的にしています。

## 同期の仕組み

- **チケットID列**（既定: `チケットID`）: 値があればそのチケットを更新、空欄なら新規作成します。
  新規作成したチケットのIDは、同期後に入力ファイルの同じ行へ自動で書き戻します（元ファイルは `<ファイル名>.bak` に保存。`--dry-run` では書き戻しません）。チケットID列がないファイルは、書き戻し時に列をヘッダの末尾へ追加します。
- **同期結果の書き戻し**（既定: 有効）: 同期後、チケットの表の各行に次の3列を書き込みます（チケットIDと同じ1回の書き込みで、`.bak` も1つ。`--dry-run` では書きません）。列がなければヘッダの末尾に追加します（Excel のテーブルはテーブルを右に広げます。テーブルのすぐ右の列が使われている場合は追加せず警告するので、テーブルに列を追加してください）。

  | 列（既定名） | 内容 |
  |---|---|
  | `最終同期日時` | 実行した日時 `yyyy/MM/dd HH:mm:ss`（文字列。1回の実行で全行同じ値） |
  | `同期結果` | `作成` / `更新` / `変更なし` / `エラー` / `未実行` |
  | `エラー理由` | エラー・未実行の理由（ログと同じ内容）。成功した行は空にする（前回のエラーは消える） |

  - `未実行` は、親の行の同期に失敗したため子の行を飛ばした場合や、処理が中止された場合です。
  - **入力エラー**（親の行がない・チケットIDの重複・不明なトラッカーなど）で Redmine に書き込まずに中止した場合も書き込みます。エラーの行は `エラー` と理由、ほかの行は `未実行`（`入力エラーのため同期を中止しました…`）。行に結び付かないエラー（ルートチケットが見つからない等）はログだけで、行はすべて `未実行` になります。Redmine に接続できないなどで中止した場合も各行は `未実行` と理由です。
  - 3列は解析・差分に使いません（値を変えても Redmine は更新されません。3列だけに値が残った行は空行として扱います）。列名は `sync.columns.lastSyncedAtColumn` / `syncResultColumn` / `syncErrorColumn` で変更できます。
  - 結果の列のセルが数式の場合は上書きせず、警告をログに出して続行します。
  - ファイルに書き込めない場合（Excel で開いたままなど）はエラーをログに出します。Redmine への同期結果はそのままです（新規作成したIDを書けなかった場合は、ログの「行 → チケット番号」を手で入力してください）。
  - 書き戻さない場合は `sync.resultColumns.enabled: false` または CLI `--no-result-columns`。複数ファイルの同期では、ファイルごとにその行の結果を書きます。
- **トラッカー列**（既定: `トラッカー`）: 行ごとのトラッカー名（またはID）。`sync.trackerMap`（名前→ID）で変換し、そこにない名前は Redmine の `GET /trackers.json` から解決します。空欄の場合は `sync.tracker`（`enabled: true` の場合）の値を使い、それもなければ新規作成はエラー・更新はトラッカーを変更しません。
- **親子関係**: 親チケットIDは持たず、階層列（既定: 大分類 → 中分類 → 小分類 → 成果物 → タスク）だけで決めます。値が入っている一番深い階層列がその行のレベルです。親は「その行の値が入っている階層列から、一番深い値を1つ取り除いたもの」とまったく同じ階層列・値を持つ行です。途中の階層列は空欄にでき、空欄は「その階層を飛ばす」ことを表します（例: 大分類の直下のタスク、中分類の直下のタスク）。親→子の順に作成し、同じ実行内で作成した親のIDを子に設定します。更新時も毎回階層から親を設定するため、行を移動すると親子関係も付け替わります（最上位へ移動した場合は親を外します）。
- **件名**: `タスク` 列、なければ一番深い階層の値。
- **検証**: 次の場合は Redmine に一切書き込まずに終了します（行番号と階層パスをログに出力、終了コード1）。
  - 親の行がファイルにない（仮想親モードを有効にした場合は、エラーにせず仮想親チケットを作成します。下記「仮想親チケット」）
  - 階層パスがまったく同じ行が2つ以上ある／階層列がすべて空の行がある／一番浅い階層列（大分類）が空欄の行がある（`fillDownHierarchy: true` の場合を除く）
  - チケットIDが数値でない（`#123` 形式は可）、または同じチケットIDが複数行にある
  - トラッカー名が見つからない
- **Redmineの現在の状態が正**: データベースは使いません。同期開始時に同期先プロジェクトのチケットを全件取得し（`GET /issues.json?project_id=...&subproject_id=!*&status_id=*` を100件ずつページング。クローズ済みを含み、サブプロジェクトは含まない）、以下の判定に使います。
- **更新対象の確認**: チケットIDが同期先プロジェクトのチケットにない（Redmine に存在しない、または別プロジェクト・サブプロジェクトのチケット）場合は、その行をエラーとしてスキップし（子の行もスキップ）、他の行は続行します。エラーは最後にまとめて出力します。
- **論理削除**: 同期先プロジェクトのチケットのうち、今回のファイル（複数指定時はそのすべて）と `sync.files` のどのファイルのチケットID列にも記載がなく、今回作成したチケット（仮想親を含む）でもないものを削除候補とします（すべてのファイルの同期後に1回だけ判定。詳細は「複数の Excel で1つのプロジェクトを更新する」）。**Redmine で手動作成したチケットも候補になります**（ファイルに行を追加してチケットIDを書けば対象外。`sync.deletion.keepManualIssues: true` で手動作成分を除外できます。下記）。物理削除はせず、`sync.deletion.statusId` が設定されていればそのステータスへ変更します（既にそのステータスのチケットは候補にしません）。未設定の場合は候補を警告ログに出すだけで何も変更しません。
- **変更なしスキップ**: 送信する項目（件名・トラッカー・ステータス・親・開始日・期日・進捗率・担当者・説明・カスタムフィールド）を Redmine の現在の値と比較し、すべて同じなら更新をスキップします（`--force-update` で無効化）。更新した場合はログに変わった項目名（`changes=subject,due_date` など）を出力します。ファイルで空欄の日付などは送信しないため比較もしません。
  - Redmine の設定で親チケットの開始日・期日・進捗率を子から算出する場合、親の行にそれと異なる値を書くと毎回「更新」になります（Redmine 側で無視されるだけで害はありません）。気になる場合は親の行の日付・進捗率を空欄にしてください。
- **仮想親チケット（任意。既定は無効）**: `sync.virtualParents.enabled: true`（または CLI `--virtual-parents`）にすると、親の行がファイルにない行の祖先を「仮想親チケット」として自動で作成・更新します（`--no-virtual-parents` で設定より優先して無効化）。
  - 対象: 親の行（一番深い値を1つ取り除いた階層）がない場合、その祖先を最上位まで順に補います。ファイルにある行は常に優先し、欠けている階層だけを仮想親にします。階層を飛ばした行の祖先は、飛ばした階層を空欄のまま扱います。件名はその階層の値です。
  - トラッカー: `sync.virtualParents.trackerId`（名前またはID。名前は `trackerMap` → Redmine のトラッカー名で解決）。省略時は「サマリ」。解決できなければ検証エラー（Redmine は変更しません）。
  - 開始日＝直下の子（仮想親を含む）の最小、期日＝最大、進捗率＝進捗率のある子の平均（切り捨て。1件もなければ送らない）。ステータスは、作成時だけ `sync.virtualParents.status`（名前またはID。名前は `statusMap` → Redmine のステータス名で解決）を送ります。省略時は送りません（Redmine の既定）。既存の仮想親の更新ではステータスを送らず、比較にも使いません（自動完了や手動の変更を保ちます）。Redmine にないステータスを指定すると検証エラー（Redmine は変更しません）。担当者・カスタムフィールドも送りません。作成時だけ説明に `[redmineUpster] 仮想親チケット（Excelに行がないため自動作成）` を入れます。
  - 仮想親にはチケットID列がないため、**毎回 Redmine から見つけ直します**。浅い階層から順に、同期先プロジェクトのチケットのうち「親チケットが同じ（最上位は親なし）・件名が完全一致・トラッカーが仮想親のトラッカー」で、ファイルの行のチケットIDでも論理削除ステータスでもないものを探します。説明に上の目印があるものを優先し、その中で最も小さい番号を使います（複数あれば警告ログ）。見つからなければ新規作成し、そのIDを子の親に設定します。見つかれば通常の行と同じく現在値と比較し、同じならスキップします。
  - 今回も必要な仮想親は論理削除の候補になりません。子の行がなくなって不要になった仮想親は、ほかのチケットと同じく論理削除の候補になります（論理削除済みの仮想親は再利用せず、再び必要になれば新しく作ります）。
  - 仮想親の件名を Redmine で変えると別のチケットとして扱われ、新しい仮想親が作られます（古いものは論理削除の候補）。
- **手動作成したチケットを論理削除しない（任意。既定は無効）**: `sync.deletion.keepManualIssues: true` にすると、論理削除の候補のうち作成者（`/issues.json` の `author`）が API キーのユーザー（`GET /users/current.json`）でないチケットを除外し、ログに `論理削除の対象外（Redmineで手動作成）: #123 件名（作成者: 名前）` と件数を出します（dry-run も同じ）。プロジェクト全体・ルートチケット配下・複数ファイルのどれでも有効で、親チケットの自動完了には影響しません。作成者の情報がないチケットは手動作成として扱い、`/users/current.json` を取得できない場合は安全のため論理削除を行いません。**注意**: API キーと同じアカウントで手動作成したチケットは区別できません（論理削除されます）。また、もともと手動作成したチケットのIDを Excel に書いて同期し、あとで Excel から消した場合は手動作成と判断され、論理削除されません。API キーにはツール専用のアカウントを使い、まず `--dry-run` で確認してください。
- **親チケットの自動完了（任意。既定は無効）**: `sync.autoCloseParents.enabled: true` にすると、同期の最後に子チケットがすべて終了ステータスの親を完了にし（深い階層から再帰的に）、子に着手済みのチケットがある新規の親を進行中にします（`inProgress: false` で無効）。子は既定では Redmine の子チケットすべて（Excel にないものを含む）で判定します。`sync.autoCloseParents.ignoreNotInExcel: true` にすると、Excel で管理しているチケット（同期したファイル・`sync.files` のファイルのチケットIDと、今回作成したチケット。仮想親を含む）だけで判定し、Redmine で手動作成した子などは無視します（無視した子は変更しません。判定に使う子が1つもない親は完了・進行中にしません。`sync.files` のファイルが読めない場合は安全のため自動完了しません）。
  - dry-run では `DRY_RUN CREATE (仮想親) [大分類 > 中分類]` のように表示し、ログの `VIRTUAL_PARENT: n（既存 x / 新規作成 y）` と合計件数に含めます。チケットIDの書き戻しは行いません。
  - Redmine の設定で親チケットの進捗率を子から算出する場合、Redmine の計算（全子孫・工数の重み付け・完了=100%）とこのツールの平均が一致しないと、毎回 `changes=done_ratio` の更新になります（Redmine 側で無視されるだけで害はありません）。
- **完了済みの親チケットの再オープン（任意。既定は無効）**: Redmine は完了した親チケットの下に未完了の子チケットを追加・更新できません（422）。`sync.reopenParents.enabled: true` にすると、未完了のチケットを作成・更新する直前に、親チケットとその祖先のうち完了しているものを浅い階層から順に再オープンします（親の行・仮想親・ルートチケットとその祖先が対象）。書き込む子が完了している場合・変更がない場合は再オープンしません。
  - ステータス: `sync.reopenParents.status`（名前またはID。省略時は `statusMap` の「進行中」→ Redmine の「進行中」→ 最初の未完了ステータス）。Redmine にない値・終了したチケット扱いのステータスは、書き込む前に検証エラーです。
  - 再オープンした親の行は同期結果が「更新」になり、「ステータス」列（ある場合だけ）にステータス名を書き戻します（「完了」のままだと次回また完了にしようとするため）。ステータス列が空欄の親の行は、Redmine の現在のステータスのままにします。
  - API キーのユーザーのロールで、ワークフローの変更が許可されている必要があります。再オープンできなかった場合は、その子の行をエラーにしてほかの行を続けます。
  - `autoCloseParents` も有効なら、子チケットがすべて完了したときの同期で再び完了にします（ルートチケットとその祖先は自動では完了に戻しません）。dry-run では `DRY_RUN REOPEN #12 「設計」` のように表示するだけです。
- **階層の飛ばし**: 階層列の空欄は前の行の値で補完しません（空欄＝その階層を飛ばす）。例（大分類, 中分類, 小分類, 成果物, タスク）:

  | 行 | 大分類 | 中分類 | 小分類 | 成果物 | タスク | 親 |
  |----|--------|--------|--------|--------|--------|----|
  | P | A | | | | | なし（最上位） |
  | Q | A | M | | | | P |
  | R | A | M | | | T1 | Q（小分類・成果物を飛ばす） |
  | S | A | | | | T2 | P（中分類〜成果物を飛ばす） |

  - 同じ大分類・中分類が続く行は、**各行に値を入れるか、Excel（xlsx/xls）でセル結合**してください。縦方向に結合したセルは、結合範囲の各行にその値が入っているものとして読みます（横方向に結合した右側の列は空欄＝飛ばしのまま）。CSV には結合がないため、各行に値を入れます。
  - 一番浅い階層列（大分類）が空欄の行は検証エラーになります（前行の値を引き継ぐ前提のシートを誤って最上位に作らないため）。
  - 階層列は `sync.columns.hierarchy`（既定: 大分類〜タスク）ですが、その列がファイルに揃っていない場合は、設定の列・既定の列・旧形式（`Lv.01`〜`Lv.06` ＋ `タスク`）のうちファイルにある列が最も多いものを使い、使った列を警告ログに出します（1つもなければ検証エラー）。
  - 旧来の「前行値の補完」が必要な場合は `sync.columns.fillDownHierarchy: true` を設定します。一番深い値より左の空欄を前の行の値で補完しますが、**この設定では階層を飛ばした行は作れません**（上の S は A > M の下になります）。

## ビルド

```bash
./mvnw clean package
```

成果物: `target/redmineUpster-0.0.1-SNAPSHOT.jar`

## 配布版（Java同梱・インストール不要）のビルド

`jpackage`（JDK 17以上に同梱）で Java ランタイムを同梱したアプリフォルダ（app-image）を作ります。jpackage は実行したOS向けしか作れないため、Windows 版は GitHub Actions（`.github/workflows/package.yml`）の `windows-latest` で作成し、artifact **`redmineUpster-windows`** としてアップロードします（全ブランチの push と手動実行で動作。先に ubuntu で `mvn -B test`）。

- **リリース**: `v` で始まるタグ（例: `v1.0.0`）を push すると、同じワークフローが GitHub Release を作成し、`redmineUpster-windows-<タグ>.zip` を添付します（`release` ジョブだけ `contents: write`）。Release の添付ファイルは GitHub にログインしなくてもダウンロードできます（リポジトリが公開の場合）。例: `git tag v1.0.0 && git push origin v1.0.0`。jpackage のバージョンはタグの数字部分（`v1.2.3-rc1` → `1.2.3`）。
- **GitHub Actions を使わずに作る**: Windows に JDK 17 以上（jpackage 同梱）と Maven を入れ、リポジトリのフォルダで `powershell -ExecutionPolicy Bypass -File packaging\package-windows.ps1` を実行すると、`target\package\redmineUpster-windows.zip` ができます（WiX などの追加インストールは不要）。

| コマンド | 出力 |
|----------|------|
| `powershell -ExecutionPolicy Bypass -File packaging\package-windows.ps1`（Windows + JDK + Maven） | `target\package\redmineUpster\redmineUpster.exe` と `redmineUpster-windows.zip` |
| `bash packaging/package-linux.sh`（Linux + JDK + Maven、動作確認用） | `target/package/redmineUpster/bin/redmineUpster` と `redmineUpster-linux.tar.gz` |

- 同梱する Java モジュールは `packaging/modules.txt`（Windows は `jdk.crypto.mscapi` を追加）。Shift_JIS の CSV に `jdk.charsets`、HTTPS に `jdk.crypto.ec` が必要です。
- 配布フォルダには `sync-config.yml`（サンプル）、`run-dry-run.bat` / `run.bat`（WBS ファイルをドラッグ＆ドロップして実行）、`settings.bat`（設定画面）、`USER_GUIDE.md`、`sample-wbs.xlsx` / `sample-wbs.csv` を同梱します（`packaging/dist/`）。配布版の `sync-config.yml` は `excel.table: "取込表"` が有効で、`sample-wbs.xlsx` をそのまま読めます（CSV では無視）。

## CLI実行

```bash
java -jar redmineUpster.jar --sync [オプション]
```

### 引数

| 引数 | 必須 | 説明 |
|------|------|------|
| `--sync` | いいえ | 同期を実行（`--file` を指定すれば省略可。引数なし・`--help` は使い方を表示） |
| `--config=<path>` | いいえ | 設定ファイルパス（省略時: 環境変数 `SYNC_CONFIG_PATH` → カレントディレクトリ → 実行ファイル/jarと同じフォルダの `sync-config.yml`） |
| `--project=<name>` | いいえ | 使用するプロジェクト名（デフォルト: `default=true`のプロジェクト） |
| `--file=<path>` | いいえ | 同期するCSV/Excelファイルのパス。複数回指定すると指定した順に1つずつ同期。省略時は `sync.files` のファイル（どちらもなければエラー） |
| `--dry-run` | いいえ | ドライランモード（実際のRedmine更新なし） |
| `--log-dir=<path>` | いいえ | ログ出力ディレクトリ（デフォルト: カレントディレクトリの `logs`） |
| `--debug` | いいえ | デバッグログを出力（APIリクエスト/レスポンス等） |
| `--force-update` | いいえ | 更新スキップを無効化して全件Update |
| `--sheet=<名前 or 番号>` | いいえ | 読み込む Excel のシート（シート名、または1始まりの番号）。`sync.excel.sheet` より優先 |
| `--table=<名前>` | いいえ | 読み込む Excel のテーブル名。`sync.excel.table` より優先（`--sheet` より優先） |
| `--virtual-parents` / `--no-virtual-parents` | いいえ | 親の行がない行の祖先を仮想親チケットとして作成する／しない（`sync.virtualParents.enabled` より優先） |
| `--no-result-columns` | いいえ | 同期結果（最終同期日時・同期結果・エラー理由）を入力ファイルに書き込まない（`sync.resultColumns.enabled` より優先） |
| `--root-issue=<チケット番号>` | いいえ | ルートチケット。今回同期するすべてのファイルの最上位の行を、このチケットの子にする（`sync.files` の `rootIssueId` より優先）。数値でなければエラー。`--export` と指定すると、このチケットの配下だけを出力 |
| `--targets=<対象>` | いいえ | 同期・出力する対象（`tickets`, `users`, `groups` のカンマ区切り）。省略時は設定の `sync.targets`、それもなければファイルにある表すべて（`--export` はすべて） |
| `--export` | いいえ | 同期の代わりに、プロジェクトのチケットと Redmine のユーザー・グループ・グループメンバー、参照用のトラッカー・ステータス・カスタムフィールド（選択肢）を `--file` の .xlsx に出力（そのまま `--sync` の入力に使える） |
| `--backup` | いいえ | 同期の代わりに、プロジェクトの全内容（クローズ済み・サブプロジェクトを含むチケット、履歴、ウォッチャー、関連、添付ファイル、作業時間、バージョン、カテゴリ、メンバー、Wiki、ユーザー・グループ、参照用一覧）を読み取り専用の .xlsx に書き出す（`--sync` の入力にはならない）。既定の出力先は `<fullBackup.dir または ./backup>/<プロジェクト識別子>_yyyyMMdd_HHmmss.xlsx`（`--file` で指定可） |
| `--backup-dir=<path>` / `--keep=<n>` / `--all-projects` | いいえ | `--backup` の出力先フォルダ／残す世代数（0＝すべて）／設定のすべてのプロジェクトを1ファイルずつ |
| `--all-redmine-projects` | いいえ | `--backup` で Redmine の全プロジェクト（設定にないものも）を1ファイルずつ（`fullBackup.allRedmineProjects: true` と同じ。`--all-projects` より優先、`--file` とは併用不可）。すべて見るには管理者の API キーが必要 |
| `--no-journals` / `--no-attachments` / `--no-time-entries` / `--no-wiki` | いいえ | `--backup` で履歴・ウォッチャー／添付ファイルのダウンロード／作業時間／Wiki を省く |
| `--settings` | いいえ | 同期の代わりに設定画面を開き、`--config` の設定ファイル（省略時は同期と同じ探し方）を編集する |
| ~~`--relink-parent`~~ | - | **廃止**（親子は毎回階層から再設定するため不要。指定しても警告を出して無視） |
| ~~`--reset-sync`~~ | - | **廃止**（物理削除を行わない方針のため。指定しても警告を出して無視） |

### 実行例

```bash
# 最小構成
java -jar redmineUpster.jar --sync --file=tasks.csv

# 全オプション指定
java -jar redmineUpster.jar \
  --sync \
  --config=/etc/redmine-sync/sync-config.yml \
  --project="本番環境" \
  --file=/data/tasks.csv \
  --log-dir=/var/log/redmine-sync/

# ドライラン（本番実行前の確認）
java -jar redmineUpster.jar --sync --file=tasks.csv --dry-run

# デバッグログ付き実行
java -jar redmineUpster.jar --sync --file=tasks.csv --debug

# 更新スキップを無効化（全件Update）
java -jar redmineUpster.jar --sync --file=tasks.csv --force-update

# 複数ファイルを順に同期（sync.files に書いてあれば --file は省略可）
java -jar redmineUpster.jar --sync --file=wbs-設計.xlsx --file=wbs-開発.xlsx
```

### 複数の Excel で1つのプロジェクトを更新する

設定ファイル（`sync-config.yml`）は1つで足ります。ファイルは指定した順に1つずつ同期します（並列・結合はしません）。

- `--file=` を繰り返すか（配布版では `run.bat` に複数ファイルをまとめてドラッグ＆ドロップ）、`sync.files` にファイルを書いて `--file` を省略します（`run.bat` をドロップなしで実行）。`sync.files` の相対パスは設定ファイルのフォルダ基準です。
- 先にすべてのファイルを解析・検証し、1つでもエラーがあれば Redmine には一切書き込みません。その後ファイルごとに同期し、IDの書き戻しと `.bak` もファイルごとです。2つ目以降のファイルは Redmine の現在の状態（前のファイルで作成したチケット・ユーザー）を反映してから同期します。チケットの一覧を全件取得するのは、同じ範囲（同じルートチケット、またはプロジェクト全体）につき原則1回だけで、2つ目以降は前回から更新されたチケットだけを取得します（`updated_on=>=日時` と件数の確認。削除・範囲外からの移動などで一覧が合わないときは全件を取得し直します）。論理削除・親チケットの自動完了の前には、安全のためもう一度全件を取得します。回数はログの `Issue list fetches: full=… delta=… (file sync), final=…` で確認できます。
- **`sync.files` にはそのプロジェクトのファイルをすべて書いてください。** 論理削除はすべてのファイルの同期後に1回だけ行い、対象は「今回同期したファイル・`sync.files` のファイル（同期しないものもチケットID列と必要な仮想親を読む）・今回作成したチケット」のどれにもないチケットだけです。`sync.files` のファイルが見つからない・読めない・検証エラーがある場合は、安全のため論理削除を行いません。

```yaml
    sync:
      files:
        - "wbs-設計.xlsx"
        - "wbs-開発.xlsx"
```

#### WBS ごとのルートチケット

`sync.files` の要素を `{ path: ..., rootIssueId: 番号 }` と書くと（`--root-issue=番号` は今回のすべてのファイルに適用）、そのファイルの最上位の行（親行がない行。最上位の仮想親を含む）を、親なしではなく既存チケットの子として同期します。

- ルートチケットは Redmine に書き込む前に確認します。見つからない・論理削除ステータス・ファイルの行のチケットIDに同じ番号がある場合は検証エラーです。別プロジェクト（親プロジェクトなど）のチケットも指定できます。
- ルートチケット（今回同期したファイル・`sync.files` のファイルのもの）とその祖先は論理削除しません。
- **今回同期するすべてのファイルにルートチケットがある場合、論理削除の対象はそれらのルートチケットの配下（子孫）だけ**です。ルートチケットのないファイルが1つでもあれば、従来どおりプロジェクト全体が対象です（どちらを使ったかはログに出ます）。
- **今回同期するすべてのファイルにルートチケットがある場合、Redmine からはルートチケットの配下だけを取得します**（`GET /issues.json?...&parent_id=~番号`。ルートごとに1回。プロジェクト全体は取得しないので、チケットが多いプロジェクトでも速い）。ルートチケットのないファイルがあれば、そのファイルの同期と論理削除・親チケットの自動完了ではプロジェクト全体を取得します。`--export` でもルートチケットがあれば配下だけを取得します。`parent_id=~` に対応していない古い Redmine で子孫以外が返った場合は、警告ログを出して取得結果から子孫だけに絞り込みます（結果は同じで、速くならないだけ）。ルートの配下にない行のチケット（ルートの下へ移すもの）は個別に取得して通常どおり更新します。

```yaml
    sync:
      files:
        - { path: "wbs-設計.xlsx", rootIssueId: 123 }
        - { path: "wbs-開発.xlsx", rootIssueId: 124 }
```

### Excel 出力とユーザー・グループの Upsert

```bash
# プロジェクトのチケット＋ユーザー＋グループを Excel に出力（ユーザー・グループは管理者の API キーが必要）
java -jar redmineUpster.jar --export --file=redmine.xlsx

# ルートチケット #123 の配下だけを出力（ルート自身は出力せず、ルートの子が最上位の行になる。
# 出力先が sync.files にあれば、指定しなくてもそのファイルの rootIssueId を使う）
java -jar redmineUpster.jar --export --file=WBS-A.xlsx --root-issue=123

# 出力した Excel を編集して取り込む（ユーザー → グループ → チケットの順に Upsert）
java -jar redmineUpster.jar --sync --file=redmine.xlsx --dry-run

# ユーザーとグループだけ出力・取り込む（配布版は export-users.bat → users-dry-run.bat / users.bat）
java -jar redmineUpster.jar --export --file=users.xlsx --targets=users,groups
java -jar redmineUpster.jar --sync --file=users.xlsx --targets=users,groups
```

- 出力するシート: 「チケット」「ユーザー」「グループ」「グループメンバー」（1行に グループ名・ログインID・氏名）と、参照用の「トラッカー」（使う標準フィールドに ○）「ステータス」「カスタムフィールド」（対象・形式・必須・トラッカーごとの ○・取込列名）「カスタムフィールド選択肢」（1行に1つ）。参照用のシートは `--sync` では読みません。カスタムフィールドの一覧は管理者の API キーが必要で、取得できない（403）場合は警告してその2枚を省略します。
- グループのメンバーは「グループメンバー」シートで取り込みます。**シートに書いたグループはシートの行がメンバーのすべて**になり、書いていないグループは変更しません（0人にするにはログインID空欄の行を1行）。以前の「グループ」シートの `メンバー` 列（カンマ区切り）も引き続き取り込めますが、同じグループを両方に書くとエラーです。シート名は `sync.groupMembers.sheet` で変更できます。

- 「ユーザー」シートには基本の列（ID・ログインID・姓・名・メールアドレス・管理者・状態・パスワード・`CF:名前`）のほか、設定の列（`メール通知`・`通知するプロジェクト`・`言語`・`認証方式`・`パスワード変更を要求`・`メール非公開`・`タイムゾーン`・`コメントの表示順` などの個人設定、`パスワード再発行`）を書けます。空欄は変更しないので、列に全員分の値を入れると一括で変更できます。個人設定は `PUT /users/:id.json` の `pref` で送ります。Redmine の API（5.x/6.x の `/users.json`・`/users/:id.json`）は個人設定・メール通知・言語・認証方式を返さないため、`--export` ではこれらの列は常に空欄（書き込み専用。見出しのコメントにも記載）で、値を入れたセルは毎回送ります。参照用に `作成日`・`最終ログイン`・`パスワード変更日`・`2段階認証` も出力します（取り込みでは読みません）。`sync.targets: "users,groups"` を書くと、そのプロジェクトは `--targets` なしでもユーザー・グループだけを扱います。

詳細（列の意味・空欄の扱い）は [docs/USER_GUIDE.md](docs/USER_GUIDE.md) の「Excel 出力とユーザー・グループ」を参照してください。

### 全内容のバックアップ（--backup）

```bash
# 既定のプロジェクトを ./backup/<識別子>_yyyyMMdd_HHmmss.xlsx に（添付は <同じ名前>_files/）
java -jar redmineUpster.jar --backup
# すべてのプロジェクトを、新しい 7 世代だけ残して（Jenkins の定期実行向け。配布版は backup.bat /y ...）
java -jar redmineUpster.jar --backup --all-projects --backup-dir=/var/backup/redmine --keep=7
# Redmine の全プロジェクト（sync-config.yml にないものも）を1ファイルずつ
java -jar redmineUpster.jar --backup --all-redmine-projects --backup-dir=/var/backup/redmine --keep=7
```

- Redmine が使えなくなったとき用の読み取り専用のバックアップ（自動の復元機能はない）。設定は最上位またはプロジェクトの `sync.fullBackup`（`dir`・`keep`・`journals`・`attachments`・`timeEntries`・`wiki`・`threads`。プロジェクト側が項目ごとに優先、`dir` は設定ファイルのフォルダ基準）。同期の `.bak` とは別。
- チケットは100件ずつ取得して SXSSF で逐次書き出すため、5〜10万件でもメモリはほぼ一定（疑似 Redmine で 5 万件・履歴なし約 7 秒、`-Xmx256m`）。履歴・ウォッチャーはチケットごとの GET（`threads` 本で同時取得）。
- `--all-redmine-projects`（または `fullBackup.allRedmineProjects: true`）: `--project`（省略時は既定のプロジェクト）の接続設定で `GET /projects.json` を100件ずつ取得し、Redmine の全プロジェクトを `<Redmine の識別子>_yyyyMMdd_HHmmss.xlsx` に1つずつ書き出す（世代管理も識別子ごと）。API キーで見えるプロジェクトだけが対象のため、すべてを対象にするには管理者の API キーを使う（アーカイブ済みは返らないので対象外）。オプションは、同じ `baseUrl` で `redmine.projectId`（識別子または数値ID）が一致する設定のプロジェクトがあればその `fullBackup`、なければ選んだプロジェクトのもの（CLI が優先）。サブプロジェクトは別のファイルになるため、各ファイルのチケット・作業時間はそのプロジェクトのものだけ（`subproject_id=!*`）。一覧を取得できなければ終了コード 1、1つのプロジェクトの失敗は続行して最後に 1。
- 403/404（モジュール無効・権限なし）のものは警告して該当シートを省略し、終了コード 0。チケットを取得できないなど致命的な場合は 1 で、書きかけの `.tmp` は削除。32,767 文字超のセルは全文を `_files/long_text/` に、1,048,575 行超は `チケット(2)` などに続ける。

## 設定ファイル（sync-config.yml）

複数のプロジェクト環境を1ファイルで管理できます。

バックアップ（`.bak`）の保存先は、設定ファイルの最上位の `backup: { dir: "backup" }`（全プロジェクト共通。設定画面で保存したときの `sync-config.yml.bak` もここ）と、プロジェクトごとの `sync.backup.dir`（共通より優先。WBS の書き戻し・`--export` の上書き前の退避に使用）で変えられます。省略・空欄なら従来どおり元のファイルと同じフォルダ。相対パスは設定ファイルのフォルダ基準、`${ENV}` 可、フォルダがなければ作成します。同名の `.bak` は上書きします。ただし1回の実行で別フォルダの同じファイル名（例: `設計/WBS.xlsx` と `開発/WBS.xlsx`）を同期する場合は、`WBS.xlsx.設計-1a2b3c4d.bak` のように元のフォルダ名と識別子を付けて上書きし合わないようにします。

YAML を手で書く代わりに、設定画面でも編集できます（Swing。Spring を起動せずにすぐ開きます）。保存すると YAML のコメントは消え、保存前の内容を `sync-config.yml.bak` に残します（画面にない項目や `${REDMINE_API_KEY}` はそのまま残ります）。配布版では `settings.bat` をダブルクリックします。

```bash
java -jar redmineUpster.jar --settings --config=sync-config.yml   # --config 省略時は同期と同じ探し方
```

```yaml
projects:
  - name: "本番環境"
    default: true
    redmine:
      baseUrl: "https://redmine.example.com"
      apiKey: "${REDMINE_API_KEY}"
      projectId: "project-id"
      proxy:              # HTTP(S) プロキシ（省略・host 空欄なら直接接続。JVM の -Dhttps.proxyHost などがあればそれに従う）
        host: "proxy.example.co.jp"
        port: 8080        # 省略時 8080
        user: "${PROXY_USER}"          # Basic 認証（省略時は認証なし）
        password: "${PROXY_PASSWORD}"
        noProxyHosts: ["localhost", "*.internal.example.co.jp"]   # "a|b" や "a,b" の文字列も可
    sync:
      tracker:            # トラッカー列が空欄の行に使う既定値
        enabled: true
        value: "タスク"
      trackerMap:         # トラッカー名 → ID（ないものは /trackers.json から解決）
        "タスク": 2
        "サマリ": 6
      deletion:           # Excelから消えたチケットの論理削除
        statusId: 6       # 省略時は候補をログに出すだけ
        keepManualIssues: false  # true: 作成者が API キーのユーザーでないチケット（手動作成）は論理削除しない
      virtualParents:     # 親の行がない階層を仮想親チケットとして自動作成（既定: 無効）
        enabled: false
        trackerId: "サマリ"  # 名前またはID（省略時は「サマリ」）
        # status: "新規"  # 作成するときのステータス（名前またはID。省略時は Redmine の既定）
      reopenParents:      # 完了済みの親に未完了の子を追加・更新するとき、先に親を再オープン（既定: 無効）
        enabled: false
        # status: "進行中"  # 再オープンするときのステータス（名前またはID。省略時は「進行中」→ 最初の未完了ステータス）
      status:
        enabled: true
        mode: "BY_DATES"  # または "FIXED"
        fixed: "New"
        statusMap:
          "未着手": "1"
          "進行中": "2"
          "完了": "5"
      customFieldMap:
        チーム: "12"
        工程: "13"
      customFieldDateColumns:
        - "着手実績"
        - "完了実績"
      columns:
        ticketIdColumn: "チケットID"  # Redmineのチケット番号列
        trackerColumn: "トラッカー"    # トラッカー列
        hierarchy:  # 親子関係を決める列（浅い順）
          - "大分類"
          - "中分類"
          - "小分類"
          - "成果物"
          - "タスク"
        subjectColumn: "タスク"      # 件名（空欄の行は一番深い階層列の値）
        statusColumn: "ステータス"  # CSVのステータス列（優先）
        assigneeColumn: "担当"       # Redmine assigned_to（ログインID・氏名・メール・グループ名）
        startDateColumn: "着手予定"  # Redmine start_date
        dueDateColumn: "完了予定"    # Redmine due_date
        startActualColumn: "着手実績"  # BY_DATES: 値があれば進行中
        dueActualColumn: "完了実績"    # BY_DATES: 値があれば完了
        progressColumn: "進捗率"    # Redmine done_ratio
        descriptionColumn: "説明"   # Redmine description（改行・Markdown そのまま。空欄なら送らない）
        lastSyncedAtColumn: "最終同期日時"  # 同期結果の書き戻し先（この3列は取り込みに使わない）
        syncResultColumn: "同期結果"
        syncErrorColumn: "エラー理由"
```

標準フィールドの取込列名（`sync.columns.*`）はすべて設定で変更でき、`--export` も同じ列名で出力します（未設定・空欄なら上の既定値）。設定画面（`--settings`）の「取込列名」タブでも編集できます。

環境変数は `${VAR_NAME}` 形式で参照可能です。

## 環境変数

データベースは不要です（PostgreSQL・Docker・`DB_URL` などの設定は廃止しました）。
APIキーは設定ファイルに `${REDMINE_API_KEY}` のように書いて環境変数から渡せます（直接書くこともできます）。

| 変数 | 説明 |
|------|------|
| `SYNC_CONFIG_PATH` | `--config` を省略したときの設定ファイルパス（任意） |
| 任意（例: `REDMINE_API_KEY`） | 設定ファイル中の `${VAR}` で参照 |

## ヘッダ仕様

デフォルトのCSVヘッダ:
```
チケットID,トラッカー,チーム,工程,大分類,中分類,小分類,成果物,タスク,社/組織,担当,着手予定,着手実績,完了予定,完了実績,ステータス,進捗率
```

例（親の行も明示的に書きます）:
```
チケットID,トラッカー,大分類,中分類,タスク
120,サマリ,認証システム,,
,サマリ,認証システム,ユーザー認証,
,タスク,認証システム,ユーザー認証,ログイン画面設計
```

※ チケットID列、トラッカー列、階層列、カスタムフィールド列、開始日/期限/ステータス/進捗率列は設定ファイルで変更可能です。
※ CSVの文字コードは UTF-8（BOMあり/なし）と Shift_JIS（Windows-31J）を自動判定し、書き戻し時も元の文字コード・BOM・改行コードを保ちます。Excelは既定で先頭シート（値のある最初の行がヘッダ）を読み書きします。

### Excel の読み込み元（シート・テーブル）

WBS 本体のシートが複雑な場合は、取込用のシート（例: 2枚目）に Excel のテーブル（挿入 → テーブル）を作り、それを読み込めます。

```yaml
    sync:
      excel:
        table: "取込表"   # テーブル名（テーブルの見出し行と範囲だけを読む。テーブルの外の値は無視）
        # sheet: "取込"   # シート名 または 1始まりの番号（値のある最初の行がヘッダ）
```

- 優先順位は **テーブル ＞ シート ＞ 先頭シート**。CLI の `--table=` / `--sheet=` は設定より優先します（CLI で `--sheet` だけを指定すると設定の `table` は使いません）。.xlsx / .xlsm のみ（テーブルは .xlsx / .xlsm、CSV では無視。CLI で指定した場合だけ警告）。
- テーブルが見つからない場合は、ファイル内のテーブル名を表示してエラーにします。
- 数式のセルは、Excel が保存時に計算した値を読みます（**Excel で保存してから**実行してください）。単一セル参照（`='WBS 本体'!C12` など）の参照先が空欄なら空欄として読みます（Excel は 0 を保存するため）。日付の書式が付いていない数式セルの日付（シリアル値。例: `46032`）も日付として扱います。
- メッセージの行番号は、読み込んだシートの行番号です（検証エラーには `シート「取込」行12` のようにシート名が付きます）。
- 新規作成したチケットIDは同じシート・テーブルの同じ行へ書き戻します。
  - チケットID列のセルが **単一セル参照の数式**（`=WBS!C12`、`='WBS 本体'!$C$12` など）なら、**参照先のセル**（WBS 本体側）へ書き込み、ログに出します（数式はそのまま）。
  - それ以外の数式（`=IF(...)` など）は上書きせず、行とチケット番号をエラーとしてログに出します（終了コード1）。ログの番号を手で入力してください（**入力せずに再実行すると二重作成になります**）。
  - テーブルにチケットID列がない場合は、Redmine に書き込む前にエラーで終了します（テーブルに列を追加してください）。シート指定・先頭シートの場合は従来どおりヘッダの末尾に列を追加します。

### サンプル（Excel）

`samples/sample-wbs.xlsx`（とマクロ有効形式の `samples/sample-wbs.xlsm`。マクロは入っていません）は、取込用テーブルを使う WBS の例です。

| シート | 内容 |
|--------|------|
| 1枚目「WBS」 | 人が見る・編集する表。タイトル行、大分類・中分類の縦のセル結合、色、ツールが使わない列（No・担当・工数・備考）、区切り行あり。4行目が見出し |
| 2枚目「取込」 | テーブル **`取込表`**（3行目が見出し、1行目は注意書き）。列は チケットID・トラッカー・大分類〜タスク・着手予定・完了予定・ステータス・進捗率。各セルは `=WBS!$B$5` のような「WBS」シートへの参照（結合セルは結合範囲の先頭セルを参照、進捗率は `=IF(WBS!$M$5="","",ROUND(WBS!$M$5*100,0))` で 50% → 50） |

- 大分類の直下のタスク（例: 要件定義書レビュー）、中分類の直下のタスク（例: 画面一覧作成）を含みます。
- `チケットID` 列は単純な参照なので、新規作成したチケット番号は「WBS」シートの `チケットID` 列に書き込まれます。
- 試し方: 配布版の `sync-config.yml`（`excel.table: "取込表"` が有効）の Redmine 接続先を設定して、`--dry-run` で確認してから本実行します。

```bash
java -jar target/redmineUpster.jar --sync --config=packaging/dist/sync-config.yml --file=samples/sample-wbs.xlsx --dry-run
```

- サンプルは `src/test/java/mozaki/redmineUpster/samples/SampleWorkbookGenerator.java`（Apache POI）で作成しています。数式の計算結果を保存し、Excel で開いたときにも再計算されるようにしています。作り直す場合は `mvn -q test-compile` の後、テストのクラスパスで `java mozaki.redmineUpster.samples.SampleWorkbookGenerator samples` を実行します。

## 旧方式（id列）からの移行

1. 既存チケットの行には、対応する Redmine のチケット番号を `チケットID` 列に入力します（旧 `id`/`WBS_ID` 列は同期には使われなくなります。カスタムフィールドとして送りたい場合は `customFieldColumns` に残してください）。
   同期先プロジェクトのチケットでファイルに `チケットID` が書かれていないものは、論理削除の候補になります（手動作成したチケットを含む）。
2. `トラッカー` 列を追加します（または `sync.tracker` で既定値を設定）。
3. 親の行がない階層（旧方式では仮想親が自動生成されていたもの）は、親の行をファイルに追加します。仮想親として作られたチケットがある場合は、そのチケット番号を親の行の `チケットID` に入力してください。親の行を追加しない場合は `sync.virtualParents.enabled: true` で仮想親モードを使えます（旧方式で作られた仮想親も、親・件名・トラッカーが同じなら見つけて再利用します）。
4. 設定から `virtualParentTrackerId` と `externalKeyColumn` を削除します（残っていても無視されます）。
5. まず `--dry-run` で検証エラーと論理削除候補（`DRY_RUN LOGICAL_DELETE`）を確認してから実行します。旧バージョンのデータベース（`issue_link`）は使わないため、不要なら削除して構いません。

## 日付形式

`start_date` / `due_date` は以下の形式を受け付けます。

- `yyyy-MM-dd`
- `yyyy/M/d`（例: `2026-1-3` / `2026/1/3`）

日付型カスタムフィールドは `customFieldDateColumns` に列名を指定すると同様に正規化されます。

## ステータスマッピング

CSVの日本語ステータスをRedmineのステータスIDへ変換したい場合は `statusMap` を指定します。
`statusMap` の値が数値の場合は `status_id` として送信されます。

`BY_DATES` の場合は、デフォルトで `New=1` / `In Progress=2` / `Closed=5` のIDに変換されます。

## 詳細

Jenkins連携、設定ファイルの詳細、トラブルシューティングについては [docs/DEPLOY.md](./docs/DEPLOY.md) を参照してください。

設定ファイルのサンプルは [samples/sync-config.example.yml](./samples/sync-config.example.yml) を参照してください。

## ライセンス

本プロジェクトは MIT License で公開しています。詳細は [LICENSE](./LICENSE) を参照してください。

なお、Windows配布版には Java ランタイム（OpenJDK、GPLv2 with Classpath Exception）と、Apache-2.0 等の各ライセンスに基づくサードパーティライブラリが同梱されています。これらのライセンス文書は配布物の `runtime/legal` フォルダに含まれています。
