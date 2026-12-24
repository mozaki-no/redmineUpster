package mozaki.redmineUpster.config;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;

import lombok.Data;

/**
 * 同期設定プロパティクラス。
 * <p>
 * YAMLファイルから読み込まれた同期設定を保持します。
 * 設定ファイルのパスと複数のプロジェクト設定を管理します。
 * </p>
 *
 * @see ProjectConfig
 * @see RedmineConfig
 * @see SyncConfig
 */
@Data
@ConfigurationProperties(prefix = "sync")
public class SyncConfigProperties {

	/**
	 * 同期設定ファイルのパス。
	 * デフォルト値は "sync-config.yml"。
	 */
	private String configPath = "sync-config.yml";

	/**
	 * プロジェクト設定のリスト。
	 */
	private List<ProjectConfig> projects = new ArrayList<>();

	/**
	 * プロジェクト設定クラス。
	 * <p>
	 * 個別のプロジェクトに関する設定を保持します。
	 * Redmine接続情報と同期設定を含みます。
	 * </p>
	 */
	@Data
	public static class ProjectConfig {
		/**
		 * プロジェクト名。
		 */
		private String name;

		/**
		 * デフォルトプロジェクトかどうかのフラグ。
		 */
		private boolean defaultProject;

		/**
		 * Redmine接続設定。
		 */
		private RedmineConfig redmine;

		/**
		 * 同期設定。
		 */
		private SyncConfig sync;

		/**
		 * 全内容のバックアップ（--backup）の設定。設定ファイル全体の fullBackup に、
		 * プロジェクトの sync.fullBackup を項目ごとに重ねたもの（どちらもなければ既定値）。
		 */
		private FullBackupConfig fullBackup = new FullBackupConfig();

		/**
		 * バックアップ（.bak）の保存先フォルダ（絶対パスに解決済み）。
		 * プロジェクトの sync.backup.dir、なければ設定ファイル全体の backup.dir。null なら元のファイルと同じフォルダ。
		 */
		private String backupDir;
	}

	/**
	 * 全内容のバックアップ（--backup）の設定。
	 * <p>
	 * 同期の .bak（書き戻し前の退避）とは別のもの。プロジェクトの中身をすべて読み取り専用の .xlsx に書き出します。
	 * </p>
	 */
	@Data
	public static class FullBackupConfig {
		/** 出力先フォルダ（絶対パスに解決済み。null ならカレントディレクトリの backup） */
		private String dir;
		/** 残す世代数（プロジェクトごと。0 ならすべて残す） */
		private int keep;
		/** 履歴（注記・変更内容）とウォッチャーを出力する（チケットごとに1回の取得が必要） */
		private boolean journals = true;
		/** 添付ファイルをダウンロードする（一覧のシートは常に出力） */
		private boolean attachments = true;
		/** 作業時間を出力する */
		private boolean timeEntries = true;
		/** Wiki を出力する */
		private boolean wiki = true;
		/** チケットの詳細（履歴）を同時に取得する数（1〜16） */
		private int threads = 4;
		/**
		 * Redmine の全プロジェクト（設定にないものも。API キーで見えるもの）をバックアップする
		 * （--all-redmine-projects と同じ。選んだプロジェクト（--project または既定）の値を使う）
		 */
		private boolean allRedmineProjects;
	}

	/**
	 * Redmine接続設定クラス。
	 * <p>
	 * RedmineサーバーへのAPI接続に必要な情報を保持します。
	 * </p>
	 */
	@Data
	public static class RedmineConfig {
		/**
		 * RedmineサーバーのベースURL。
		 * 例: "https://redmine.example.com"
		 */
		private String baseUrl;

		/**
		 * Redmine APIキー。
		 */
		private String apiKey;

		/**
		 * 同期対象のRedmineプロジェクトID。
		 */
		private String projectId;

		/**
		 * HTTP(S) プロキシ設定（省略・host 空欄なら直接接続）。
		 */
		private ProxyConfig proxy;
	}

	/**
	 * 同期設定クラス。
	 * <p>
	 * チケット同期時のトラッカー、ステータス、カスタムフィールドの
	 * マッピング設定を保持します。
	 * </p>
	 */
	@Data
	public static class SyncConfig {
		/**
		 * 同期・出力する対象の既定（tickets,users,groups のカンマ区切り。CLI の --targets が優先）。
		 * 省略時はファイルにある表すべて（--export はすべて）。例: "users,groups"（ユーザー・グループだけをメンテする）
		 */
		private String targets;

		/**
		 * トラッカー設定。
		 */
		private TrackerConfig tracker;

		/**
		 * ステータス設定。
		 */
		private StatusConfig status;

		/**
		 * カスタムフィールドのマッピング。
		 * キーはCSV/Excelの列名、値はRedmineのカスタムフィールド名。
		 */
		private Map<String, String> customFieldMap = new HashMap<>();

		/**
		 * 日付として扱うカスタムフィールド列のリスト。
		 * 指定された列は日付正規化されます。
		 */
		private List<String> customFieldDateColumns = new ArrayList<>();

		/**
		 * トラッカー名 → トラッカーIDの対応表。
		 * Excelの「トラッカー」列の値を変換します。
		 * ここにない名前は Redmine の /trackers.json から解決します。
		 * 例: {"タスク": "2", "サマリ": "6"}
		 */
		private Map<String, String> trackerMap = new HashMap<>();

		/**
		 * 論理削除（Excelから消えたチケットのステータス変更）設定。
		 */
		private DeletionConfig deletion;

		/**
		 * 列設定。
		 */
		private ColumnsConfig columns;

		/**
		 * Excel の読み込み元（シート・テーブル）。
		 */
		private ExcelConfig excel;

		/**
		 * ユーザーの読み込み元（シート・テーブル）。省略時はシート「ユーザー」（なければユーザーは同期しない）。
		 */
		private ExcelConfig users;

		/**
		 * グループの読み込み元（シート・テーブル）。省略時はシート「グループ」（なければグループは同期しない）。
		 */
		private ExcelConfig groups;

		/**
		 * グループメンバーの読み込み元（シート・テーブル）。省略時はシート「グループメンバー」（なければ使わない）。
		 * 1行に「グループ名・ログインID」を1組書きます。このシートに書いたグループは、
		 * シートの行がそのグループのメンバーのすべてになります（グループのシートを同期する場合だけ読みます）。
		 */
		private ExcelConfig groupMembers;

		/**
		 * 仮想親チケットの自動作成（Excelに親行がない場合）の設定。
		 */
		private VirtualParentsConfig virtualParents;

		private ResultColumnsConfig resultColumns;

		/**
		 * 親チケットの自動完了（子チケットがすべて完了したら親も完了にする）の設定。
		 */
		private AutoCloseParentsConfig autoCloseParents;

		/**
		 * 完了済みの親チケットの再オープン（未完了の子チケットを追加・更新する前に親を未完了に戻す）の設定。
		 */
		private ReopenParentsConfig reopenParents;

		/**
		 * このプロジェクトを更新する Excel/CSV ファイルの一覧（任意。相対パスは設定ファイルのフォルダ基準で、
		 * 読み込み時に絶対パスへ変換済み）。
		 * <p>
		 * --file を省略した場合は、ここに書いた順にすべてのファイルを同期します。
		 * また論理削除では、ここに書いたどのファイルにもないチケットだけを対象にします
		 * （1つのファイルだけを同期しても、別のファイルのチケットを論理削除しない）。
		 * </p>
		 */
		private List<String> files = new ArrayList<>();

		/**
		 * sync.files のファイルごとのルートチケット（{@link #files} と同じパス → RedmineのチケットID）。
		 * <p>
		 * {@code files: [{ path: wbs-a.xlsx, rootIssueId: 123 }]} のように書いたファイルだけを含みます。
		 * ルートチケットがあるファイルの最上位の行（親行がない行。最上位の仮想親を含む）は、
		 * 親なしではなくルートチケットの子として同期します。
		 * </p>
		 */
		private Map<String, Long> fileRootIssueIds = new HashMap<>();
	}

	/**
	 * 親チケットの自動完了の設定クラス。
	 * <p>
	 * 有効にすると、同期の最後に、子チケットがすべて完了（Redmine の「終了したチケット」扱いのステータス）に
	 * なった親チケットを完了にします（孫→子→親の順に再帰的に）。完了した親を未完了に戻すことはしません。
	 * ルートチケットとその祖先は対象外です。
	 * </p>
	 */
	@Data
	public static class AutoCloseParentsConfig {
		/**
		 * 親チケットを自動で完了にするかどうか（既定: false）。
		 */
		private boolean enabled;

		/**
		 * 完了にするときのステータス（名前またはID）。未設定の場合は statusMap の「完了」→ Redmine の
		 * 「完了」「終了」→ 最初の終了ステータスの順に決めます。
		 */
		private String status;

		/**
		 * 子に着手済み（新規でない）のチケットがある新規の親を進行中にするときのステータス（名前またはID）。
		 * 未設定の場合は statusMap の「進行中」「作業中」→ Redmine の「進行中」「作業中」。
		 */
		private String inProgressStatus;

		/**
		 * 子に着手済みのチケットがある新規の親を進行中にするかどうか（既定: true）。
		 */
		private boolean inProgress = true;

		/**
		 * 子チケットの判定（すべて完了・着手済みがある）で、Excelにない子チケット（Redmineで手動作成したもの
		 * など）を無視するかどうか（既定: false = Redmine の子すべてで判定）。true の場合は、同期したファイル・
		 * sync.files のファイルにあるチケットと今回作成したチケット（仮想親を含む）だけで判定します。
		 * 判定に使う子が1つもない親は完了にしません。無視した子チケットは変更しません。
		 */
		private boolean ignoreNotInExcel;
	}

	/**
	 * 完了済みの親チケットの再オープンの設定クラス。
	 * <p>
	 * Redmine は完了した親チケットの下に未完了の子チケットを追加・更新できません。有効にすると、未完了の子を
	 * 書き込む直前に、親チケットとその祖先（ルートチケットとその祖先を含む）のうち完了しているものを、
	 * 浅い階層から順に再オープンします。子が完了している場合・変更がない場合は再オープンしません。
	 * </p>
	 */
	@Data
	public static class ReopenParentsConfig {
		/**
		 * 完了済みの親チケットを再オープンするかどうか（既定: false）。
		 */
		private boolean enabled;

		/**
		 * 再オープンするときのステータス（名前またはID。未完了のステータス）。未設定の場合は statusMap の
		 * 「進行中」「作業中」→ Redmine の「進行中」「作業中」→ 最初の未完了ステータスの順に決めます。
		 */
		private String status;
	}

	/**
	 * 仮想親チケットの設定クラス。
	 * <p>
	 * 有効にすると、親行がファイルにない行（例: 大分類の行がないタスク）の祖先を
	 * 「仮想親チケット」として自動作成・更新します。無効（既定）の場合は親行がないと検証エラーです。
	 * 仮想親はExcelに行がないため、次回以降は Redmine の同期先プロジェクトから
	 * （親チケット・件名・トラッカーが同じチケットとして）見つけ直します。
	 * </p>
	 */
	@Data
	public static class VirtualParentsConfig {
		/**
		 * 仮想親チケットを作成するかどうか（既定: false。CLI の --virtual-parents / --no-virtual-parents が優先）。
		 */
		private boolean enabled;

		/**
		 * 仮想親チケットのトラッカー（名前またはID。名前は trackerMap → Redmine のトラッカー名で解決）。
		 * 未設定の場合は「サマリ」。
		 */
		private String tracker;

		/**
		 * 仮想親チケットを作成するときのステータス（名前またはID。名前は statusMap → Redmine のステータス名で解決）。
		 * 未設定の場合はステータスを送らない（Redmine の既定）。既存の仮想親を更新するときは送りません。
		 */
		private String status;
	}

	/**
	 * Excel の読み込み元の設定クラス（.xlsx / .xlsm。CSV では無視）。
	 * <p>
	 * 優先順位は table ＞ sheet ＞ 先頭シート。CLI の --table / --sheet で上書きできます。
	 * </p>
	 */
	/**
	 * 同期結果（最終同期日時・同期結果・エラー理由）の書き戻し設定。
	 */
	@Data
	public static class ResultColumnsConfig {
		/** 書き戻す場合 true（既定） */
		private boolean enabled = true;
	}

	@Data
	public static class ExcelConfig {
		/**
		 * シート名、または1始まりのシート番号。値のある最初の行をヘッダとして読みます。
		 */
		private String sheet;

		/**
		 * Excel のテーブル（挿入 → テーブル）の名前。テーブルの見出し行・範囲だけを読みます。
		 */
		private String table;
	}

	/**
	 * 列設定クラス。
	 * <p>
	 * CSV/Excelの列に関する設定を保持します。
	 * 階層列、必須列、カスタムフィールド対象列を定義します。
	 * </p>
	 */
	@Data
	public static class ColumnsConfig {
		/**
		 * 階層列のリスト（親子関係推定に使用、順番が重要）。
		 * 例: ["大分類", "中分類", "小分類", "成果物", "タスク"]
		 */
		private List<String> hierarchy = new ArrayList<>();

		/**
		 * 必須列のリスト（CSVに必ず含める列）。
		 * 例: ["チケットID", "トラッカー", "チーム", "工程", ...]
		 */
		private List<String> required = new ArrayList<>();

		/**
		 * カスタムフィールドマッピング対象列のリスト。
		 * 例: ["チーム", "工程", ...]
		 */
		private List<String> customFieldColumns = new ArrayList<>();

		/**
		 * チケットID列名（Redmineのチケット番号）。
		 * 空欄なら新規作成、値があればそのチケットを更新します。
		 * 新規作成したチケットのIDはこの列へ書き戻されます。
		 * デフォルト値は "チケットID"。
		 */
		private String ticketIdColumn = "チケットID";

		/**
		 * トラッカー列名（行ごとのトラッカー名またはID）。
		 * デフォルト値は "トラッカー"。
		 */
		private String trackerColumn = "トラッカー";

		/**
		 * 件名列名。値があればチケットの件名にします（空欄なら一番深い階層列の値）。
		 * 既定の階層列の最後の列と同じ "タスク"。
		 */
		private String subjectColumn = "タスク";

		/**
		 * 担当者列名（ログインID・氏名・メールアドレス・グループ名。Redmineのassigned_to_idに反映）。
		 * デフォルト値は "担当"。
		 */
		private String assigneeColumn = "担当";

		/**
		 * 開始日列名（Redmineのstart_dateに反映）。
		 * デフォルト値は "着手予定"。
		 */
		private String startDateColumn = "着手予定";

		/**
		 * 期限列名（Redmineのdue_dateに反映）。
		 * デフォルト値は "完了予定"。
		 */
		private String dueDateColumn = "完了予定";

		/**
		 * 着手実績列名（status.mode が BY_DATES でステータス列が空欄のとき、値があれば「進行中」にする）。
		 * デフォルト値は "着手実績"。
		 */
		private String startActualColumn = "着手実績";

		/**
		 * 完了実績列名（status.mode が BY_DATES でステータス列が空欄のとき、値があれば「完了」にする）。
		 * デフォルト値は "完了実績"。
		 */
		private String dueActualColumn = "完了実績";

		/**
		 * ステータス列名（CSVのステータス値を優先する場合に使用）。
		 * デフォルト値は "ステータス"。
		 */
		private String statusColumn = "ステータス";

		/**
		 * 進捗率列名（Redmineのdone_ratioに反映）。
		 * デフォルト値は "進捗率"。
		 */
		private String progressColumn = "進捗率";

		/**
		 * 説明列名（Redmineのdescriptionに反映）。セル内の改行・Markdownはそのまま送ります。
		 * 空欄の場合は送らない（Redmineの説明を変更しない）。
		 * デフォルト値は "説明"。
		 */
		private String descriptionColumn = "説明";

		/**
		 * 階層列の空欄を前行の値で補完するか（旧来の動作）。デフォルト false。
		 * <p>
		 * false: 階層列の空欄は「その階層を飛ばした」ことを表します（例: 大分類の直下のタスク）。
		 * 同じ値が縦に続く箇所はセル結合するか、各行に値を入れてください。
		 * true: 一番深い値より左の空欄を前行の値で補完します。この場合、階層を飛ばした行は作れません。
		 * </p>
		 */
		private boolean fillDownHierarchy = false;

		/** 書き戻し: 最終同期日時の列 */
		private String lastSyncedAtColumn = "最終同期日時";

		/** 書き戻し: 同期結果（作成／更新／変更なし／エラー／未実行）の列 */
		private String syncResultColumn = "同期結果";

		/** 書き戻し: エラー理由の列 */
		private String syncErrorColumn = "エラー理由";
	}

	/**
	 * 論理削除設定クラス。
	 * <p>
	 * このツールが作成・更新したチケット（issue_link に記録されたもの）のうち、
	 * 今回のExcelに存在しないものを、指定ステータスへ変更して論理削除します。
	 * statusId を設定しない場合は、候補をログに警告として出すだけで何も変更しません。
	 * </p>
	 */
	@Data
	public static class DeletionConfig {
		/**
		 * 論理削除時に設定するステータスID（未設定の場合は変更しない）。
		 */
		private Integer statusId;

		/**
		 * true なら、作成者が API キーのユーザーでないチケット（Redmine の画面で手動作成したもの）は
		 * Excel になくても論理削除しない（未設定・false は従来どおり論理削除する）。
		 */
		private Boolean keepManualIssues;
	}

	/**
	 * トラッカー設定クラス。
	 * <p>
	 * トラッカー列が空欄の行に使用する既定トラッカーの設定を保持します。
	 * </p>
	 */
	@Data
	public static class TrackerConfig {
		/**
		 * トラッカー設定が有効かどうか。
		 */
		private boolean enabled;

		/**
		 * 使用するトラッカーの値（名前またはID）。
		 */
		private String value;
	}

	/**
	 * ステータス設定クラス。
	 * <p>
	 * チケットのステータス決定方法の設定を保持します。
	 * </p>
	 */
	@Data
	public static class StatusConfig {
		/**
		 * ステータス設定が有効かどうか。
		 */
		private boolean enabled;

		/**
		 * ステータス決定モード。
		 * "BY_DATES": 日付に基づいて自動決定
		 * "FIXED": 固定値を使用
		 */
		private String mode;

		/**
		 * 固定ステータス値。
		 * modeが"FIXED"の場合に使用されます。
		 */
		private String fixed;

		/**
		 * CSVのステータス名をRedmineのステータスID/名称に変換するマップ。
		 * 例: {"進行中": "2"}
		 */
		private Map<String, String> statusMap = new HashMap<>();
	}
}
