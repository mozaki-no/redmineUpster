package mozaki.redmineUpster.service;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.stereotype.Service;
import org.yaml.snakeyaml.Yaml;

import jakarta.annotation.PostConstruct;
import mozaki.redmineUpster.config.ProxyConfig;
import mozaki.redmineUpster.config.SyncConfigProperties;
import mozaki.redmineUpster.config.SyncConfigProperties.ExcelConfig;
import mozaki.redmineUpster.config.SyncConfigProperties.ColumnsConfig;
import mozaki.redmineUpster.config.SyncConfigProperties.AutoCloseParentsConfig;
import mozaki.redmineUpster.config.SyncConfigProperties.DeletionConfig;
import mozaki.redmineUpster.config.SyncConfigProperties.FullBackupConfig;
import mozaki.redmineUpster.config.SyncConfigProperties.ProjectConfig;
import mozaki.redmineUpster.config.SyncConfigProperties.RedmineConfig;
import mozaki.redmineUpster.config.SyncConfigProperties.StatusConfig;
import mozaki.redmineUpster.config.SyncConfigProperties.SyncConfig;
import mozaki.redmineUpster.config.SyncConfigProperties.TrackerConfig;
import mozaki.redmineUpster.config.SyncConfigProperties.ReopenParentsConfig;
import mozaki.redmineUpster.config.SyncConfigProperties.ResultColumnsConfig;
import mozaki.redmineUpster.config.SyncConfigProperties.VirtualParentsConfig;

/**
 * 同期設定サービスクラス。
 * <p>
 * YAMLファイルから同期設定を読み込み、プロジェクト設定の管理を行います。
 * 環境変数の展開、設定のバリデーション機能を提供します。
 * </p>
 *
 * @see SyncConfigProperties
 */
@Service
public class SyncConfigService {

	/**
	 * 環境変数パターン。
	 * ${VAR_NAME} または ${VAR_NAME:default} 形式をサポート。
	 */
	private static final Pattern ENV_VAR_PATTERN = Pattern.compile("\\$\\{([A-Za-z_][A-Za-z0-9_]*)(?::([^}]*))?}");

	private final SyncConfigProperties properties;

	private List<ProjectConfig> loadedProjects = new ArrayList<>();

	/** 読み込み中の設定ファイルのフォルダ（sync.files の相対パスの基準。クラスパスから読む場合は null） */
	private Path configBaseDir;

	/**
	 * コンストラクタ。
	 *
	 * @param properties 同期設定プロパティ
	 */
	public SyncConfigService(SyncConfigProperties properties) {
		this.properties = properties;
	}

	/**
	 * 初期化処理。
	 * <p>
	 * アプリケーション起動時に設定ファイルを読み込みます。
	 * 設定ファイルが見つからない場合は警告ログを出力し、空の設定で初期化します。
	 * </p>
	 */
	@PostConstruct
	public void init() {
		String configPath = properties.getConfigPath();
		if (configPath == null || configPath.isBlank()) {
			return;
		}
		try {
			loadConfig(configPath);
		} catch (IllegalArgumentException e) {
			// 設定ファイルが見つからない場合は警告のみ（CLI実行時に指定される想定）
			System.err.println("WARN: " + e.getMessage() + " (will be loaded at runtime)");
		}
	}

	/**
	 * 指定されたパスからYAML設定ファイルを読み込みます。
	 * <p>
	 * ファイルシステムのパスを最初に確認し、存在しない場合は
	 * クラスパスリソースとして読み込みを試みます。
	 * </p>
	 *
	 * @param configPath 設定ファイルのパス（ファイルシステムまたはクラスパス）
	 * @throws IllegalArgumentException 設定ファイルが見つからない場合
	 * @throws RuntimeException 設定ファイルの読み込みに失敗した場合
	 */
	public void loadConfig(String configPath) {
		Path path = Paths.get(configPath);
		if (!Files.exists(path)) {
			// Try as classpath resource
			try (InputStream is = getClass().getClassLoader().getResourceAsStream(configPath)) {
				if (is != null) {
					configBaseDir = null;
					loadFromInputStream(is);
					return;
				}
			} catch (IOException e) {
				// Fall through to throw exception
			}
			throw new IllegalArgumentException("Configuration file not found: " + configPath);
		}

		try (InputStream is = Files.newInputStream(path)) {
			configBaseDir = path.toAbsolutePath().normalize().getParent();
			loadFromInputStream(is);
		} catch (IOException e) {
			throw new RuntimeException("Failed to load configuration file: " + configPath, e);
		}
	}

	/**
	 * InputStreamからYAML設定を読み込みます。
	 *
	 * @param inputStream 読み込み元のInputStream
	 */
	@SuppressWarnings("unchecked")
	private void loadFromInputStream(InputStream inputStream) {
		Yaml yaml = new Yaml();
		Map<String, Object> root = yaml.load(inputStream);
		if (root == null) {
			loadedProjects = new ArrayList<>();
			return;
		}

		List<Map<String, Object>> projectsList = (List<Map<String, Object>>) root.get("projects");
		if (projectsList == null) {
			loadedProjects = new ArrayList<>();
			return;
		}

		loadedProjects = new ArrayList<>();
		Map<String, Object> globalFullBackup = root.get("fullBackup") instanceof Map<?, ?> m
				? (Map<String, Object>) m : Map.of();
		String commonBackupDir = backupDir(root.get("backup"), "backup");
		for (Map<String, Object> projectMap : projectsList) {
			ProjectConfig projectConfig = parseProjectConfig(projectMap);
			Object sync = projectMap.get("sync");
			String projectBackupDir = sync instanceof Map<?, ?> syncMap
					? backupDir(syncMap.get("backup"), "sync.backup") : null;
			projectConfig.setBackupDir(projectBackupDir != null ? projectBackupDir : commonBackupDir);
			Map<String, Object> merged = new HashMap<>(globalFullBackup);
			if (sync instanceof Map<?, ?> syncMap && syncMap.get("fullBackup") instanceof Map<?, ?> own) {
				own.forEach((k, v) -> merged.put(String.valueOf(k), v));
			}
			projectConfig.setFullBackup(parseFullBackupConfig(merged));
			validate(projectConfig);
			loadedProjects.add(projectConfig);
		}
	}

	/**
	 * MapからProjectConfigを解析します。
	 *
	 * @param map プロジェクト設定のMap
	 * @return 解析されたProjectConfig
	 */
	@SuppressWarnings("unchecked")
	private ProjectConfig parseProjectConfig(Map<String, Object> map) {
		ProjectConfig config = new ProjectConfig();
		config.setName(expandEnvVars((String) map.get("name")));
		config.setDefaultProject(Boolean.TRUE.equals(map.get("default")));

		Map<String, Object> redmineMap = (Map<String, Object>) map.get("redmine");
		if (redmineMap != null) {
			config.setRedmine(parseRedmineConfig(redmineMap));
		}

		Map<String, Object> syncMap = (Map<String, Object>) map.get("sync");
		if (syncMap != null) {
			config.setSync(parseSyncConfig(syncMap));
		}

		return config;
	}

	/**
	 * MapからRedmineConfigを解析します。
	 *
	 * @param map Redmine設定のMap
	 * @return 解析されたRedmineConfig
	 */
	private RedmineConfig parseRedmineConfig(Map<String, Object> map) {
		RedmineConfig config = new RedmineConfig();
		config.setBaseUrl(expandEnvVars((String) map.get("baseUrl")));
		config.setApiKey(expandEnvVars((String) map.get("apiKey")));
		config.setProjectId(expandEnvVars((String) map.get("projectId")));
		Object proxy = map.get("proxy");
		if (proxy instanceof Map<?, ?> proxyMap) {
			config.setProxy(parseProxyConfig((Map<String, Object>) proxyMap));
		} else if (proxy != null) {
			throw new IllegalArgumentException("redmine.proxy must be a map (host, port, user, password, noProxyHosts)");
		}
		return config;
	}

	/**
	 * Map から ProxyConfig を解析します（値は ${ENV} を展開）。
	 *
	 * @param map redmine.proxy の Map
	 * @return 解析された ProxyConfig
	 */
	ProxyConfig parseProxyConfig(Map<String, Object> map) {
		ProxyConfig config = new ProxyConfig();
		config.setHost(blankToNull(expandEnvVars(stringOrNull(map.get("host")))));
		String port = blankToNull(expandEnvVars(stringOrNull(map.get("port"))));
		if (port != null) {
			int value;
			try {
				value = Integer.parseInt(port.trim());
			} catch (NumberFormatException e) {
				throw new IllegalArgumentException("redmine.proxy.port must be numeric: " + port);
			}
			if (value < 1 || value > 65535) {
				throw new IllegalArgumentException("redmine.proxy.port must be 1-65535: " + port);
			}
			config.setPort(value);
		}
		config.setUser(blankToNull(expandEnvVars(stringOrNull(map.get("user")))));
		// パスワードは前後の空白も含めてそのまま使う
		String password = expandEnvVars(stringOrNull(map.get("password")));
		config.setPassword(password == null || password.isEmpty() ? null : password);
		Object noProxy = map.get("noProxyHosts");
		List<String> hosts = new ArrayList<>();
		// ${NO_PROXY:a|b} のように1つの値に複数ホストが入る場合もあるため、展開してから分ける
		List<?> rawItems = noProxy instanceof List<?> list ? list : noProxy == null ? List.of() : List.of(noProxy);
		for (Object item : rawItems) {
			if (item != null) {
				hosts.addAll(ProxyConfig.parseHostList(expandEnvVars(String.valueOf(item))));
			}
		}
		config.setNoProxyHosts(hosts);
		if (!config.isEnabled() && (config.getPort() != null || config.getUser() != null)) {
			throw new IllegalArgumentException("redmine.proxy.host is required when port or user is set");
		}
		if (config.hasCredentials()) {
			// 最初の HTTP 接続より前（設定の読み込み時）に Basic 認証を許可する
			ProxyConfig.allowBasicProxyAuthentication();
		}
		return config;
	}

	/**
	 * backup の値（{@code { dir: ... }}）から保存先フォルダを解決します。相対パスは設定ファイルのフォルダ基準。
	 *
	 * @param value backup の値
	 * @param key エラーメッセージ用のキー
	 * @return 絶対パス（未設定・空欄なら null）
	 */
	private String backupDir(Object value, String key) {
		if (value == null) {
			return null;
		}
		if (!(value instanceof Map<?, ?> map)) {
			throw new IllegalArgumentException(key + " must be a map (dir)");
		}
		String dir = blankToNull(expandEnvVars(stringOrNull(map.get("dir"))));
		if (dir == null) {
			return null;
		}
		Path path = Paths.get(dir);
		if (!path.isAbsolute() && configBaseDir != null) {
			path = configBaseDir.resolve(path);
		}
		return path.toAbsolutePath().normalize().toString();
	}

	private static String stringOrNull(Object value) {
		return value == null ? null : String.valueOf(value);
	}

	private static String blankToNull(String value) {
		return value == null || value.isBlank() ? null : value.trim();
	}

	/**
	 * MapからSyncConfigを解析します。
	 *
	 * @param map 同期設定のMap
	 * @return 解析されたSyncConfig
	 */
	@SuppressWarnings("unchecked")
	private SyncConfig parseSyncConfig(Map<String, Object> map) {
		SyncConfig config = new SyncConfig();

		Map<String, Object> trackerMap = (Map<String, Object>) map.get("tracker");
		if (trackerMap != null) {
			config.setTracker(parseTrackerConfig(trackerMap));
		}

		Map<String, Object> statusMap = (Map<String, Object>) map.get("status");
		if (statusMap != null) {
			config.setStatus(parseStatusConfig(statusMap));
		}

		Map<String, Object> customFieldMap = (Map<String, Object>) map.get("customFieldMap");
		if (customFieldMap != null) {
			Map<String, String> expandedMap = new HashMap<>();
			for (Map.Entry<String, Object> entry : customFieldMap.entrySet()) {
				String key = expandEnvVars(entry.getKey());
				String value = expandEnvVars(String.valueOf(entry.getValue()));
				expandedMap.put(key, value);
			}
			config.setCustomFieldMap(expandedMap);
		}

		List<String> customFieldDateColumns = (List<String>) map.get("customFieldDateColumns");
		if (customFieldDateColumns != null) {
			config.setCustomFieldDateColumns(new ArrayList<>(customFieldDateColumns));
		}

		Map<String, Object> trackerIdMap = (Map<String, Object>) map.get("trackerMap");
		if (trackerIdMap != null) {
			Map<String, String> expandedMap = new HashMap<>();
			for (Map.Entry<String, Object> entry : trackerIdMap.entrySet()) {
				String key = expandEnvVars(String.valueOf(entry.getKey())).trim();
				String value = expandEnvVars(String.valueOf(entry.getValue())).trim();
				if (!value.chars().allMatch(Character::isDigit) || value.isEmpty()) {
					throw new IllegalArgumentException("trackerMap value must be numeric: " + key + "=" + value);
				}
				expandedMap.put(key, value);
			}
			config.setTrackerMap(expandedMap);
		}

		Map<String, Object> deletionMap = (Map<String, Object>) map.get("deletion");
		if (deletionMap != null) {
			config.setDeletion(parseDeletionConfig(deletionMap));
		}

		config.setExcel(parseExcelConfig(map.get("excel")));
		config.setUsers(parseExcelConfig(map.get("users")));
		config.setGroups(parseExcelConfig(map.get("groups")));
		config.setGroupMembers(parseExcelConfig(map.get("groupMembers")));

		Map<String, Object> columnsMap = (Map<String, Object>) map.get("columns");
		if (columnsMap != null) {
			config.setColumns(parseColumnsConfig(columnsMap));
		}

		Map<String, Object> virtualParentsMap = (Map<String, Object>) map.get("virtualParents");
		if (virtualParentsMap != null) {
			VirtualParentsConfig virtualParents = new VirtualParentsConfig();
			Object enabled = virtualParentsMap.get("enabled");
			if (enabled != null) {
				virtualParents.setEnabled(Boolean.parseBoolean(expandEnvVars(enabled.toString()).trim()));
			}
			// trackerId / tracker のどちらでも指定できる（名前またはID）
			Object tracker = virtualParentsMap.get("trackerId") != null ? virtualParentsMap.get("trackerId")
					: virtualParentsMap.get("tracker");
			if (tracker != null && !expandEnvVars(tracker.toString()).isBlank()) {
				virtualParents.setTracker(expandEnvVars(tracker.toString()).trim());
			}
			Object virtualStatus = virtualParentsMap.get("status");
			if (virtualStatus != null && !expandEnvVars(virtualStatus.toString()).isBlank()) {
				virtualParents.setStatus(expandEnvVars(virtualStatus.toString()).trim());
			}
			config.setVirtualParents(virtualParents);
		}

		Map<String, Object> resultColumnsMap = (Map<String, Object>) map.get("resultColumns");
		if (resultColumnsMap != null) {
			ResultColumnsConfig resultColumns = new ResultColumnsConfig();
			Object enabled = resultColumnsMap.get("enabled");
			if (enabled != null) {
				resultColumns.setEnabled(Boolean.parseBoolean(expandEnvVars(enabled.toString()).trim()));
			}
			config.setResultColumns(resultColumns);
		}

		Map<String, Object> autoCloseMap = (Map<String, Object>) map.get("autoCloseParents");
		if (autoCloseMap != null) {
			AutoCloseParentsConfig autoClose = new AutoCloseParentsConfig();
			Object enabled = autoCloseMap.get("enabled");
			if (enabled != null) {
				autoClose.setEnabled(Boolean.parseBoolean(expandEnvVars(enabled.toString()).trim()));
			}
			Object status = autoCloseMap.get("status");
			if (status != null && !expandEnvVars(status.toString()).isBlank()) {
				autoClose.setStatus(expandEnvVars(status.toString()).trim());
			}
			Object inProgressStatus = autoCloseMap.get("inProgressStatus");
			if (inProgressStatus != null && !expandEnvVars(inProgressStatus.toString()).isBlank()) {
				autoClose.setInProgressStatus(expandEnvVars(inProgressStatus.toString()).trim());
			}
			Object inProgress = autoCloseMap.get("inProgress");
			if (inProgress != null) {
				autoClose.setInProgress(Boolean.parseBoolean(expandEnvVars(inProgress.toString()).trim()));
			}
			Object ignoreNotInExcel = autoCloseMap.get("ignoreNotInExcel");
			if (ignoreNotInExcel != null) {
				autoClose.setIgnoreNotInExcel(
						Boolean.parseBoolean(expandEnvVars(ignoreNotInExcel.toString()).trim()));
			}
			config.setAutoCloseParents(autoClose);
		}

		Map<String, Object> reopenMap = (Map<String, Object>) map.get("reopenParents");
		if (reopenMap != null) {
			ReopenParentsConfig reopen = new ReopenParentsConfig();
			Object enabled = reopenMap.get("enabled");
			if (enabled != null) {
				reopen.setEnabled(Boolean.parseBoolean(expandEnvVars(enabled.toString()).trim()));
			}
			Object status = reopenMap.get("status");
			if (status != null && !expandEnvVars(status.toString()).isBlank()) {
				reopen.setStatus(expandEnvVars(status.toString()).trim());
			}
			config.setReopenParents(reopen);
		}

		List<FileEntry> fileEntries = parseFileEntries(map.get("files"));
		List<String> files = new ArrayList<>();
		Map<String, Long> fileRootIssueIds = new HashMap<>();
		for (FileEntry entry : fileEntries) {
			files.add(entry.path());
			if (entry.rootIssueId() != null) {
				fileRootIssueIds.put(entry.path(), entry.rootIssueId());
			}
		}
		config.setFiles(files);
		config.setFileRootIssueIds(fileRootIssueIds);

		// targets: "users,groups" または [users, groups]
		Object targets = map.get("targets");
		if (targets instanceof List<?> list) {
			config.setTargets(String.join(",", list.stream().map(String::valueOf).toList()));
		} else if (targets != null) {
			config.setTargets(expandEnvVars(targets.toString()));
		}

		return config;
	}

	/**
	 * 全内容のバックアップ（最上位の fullBackup と sync.fullBackup を重ねたもの）を解析します。
	 * dir の相対パスは設定ファイルのフォルダ基準。
	 *
	 * @param map 設定の Map
	 * @return 解析した設定
	 * @throws IllegalArgumentException keep・threads が数値でない場合
	 */
	FullBackupConfig parseFullBackupConfig(Map<String, Object> map) {
		FullBackupConfig config = new FullBackupConfig();
		String dir = map.get("dir") == null ? "" : expandEnvVars(map.get("dir").toString()).trim();
		if (!dir.isEmpty()) {
			Path path = Paths.get(dir);
			if (!path.isAbsolute() && configBaseDir != null) {
				path = configBaseDir.resolve(path);
			}
			config.setDir(path.normalize().toString());
		}
		config.setKeep(parseNonNegativeInt(map.get("keep"), "fullBackup.keep", 0));
		config.setThreads(Math.max(1, Math.min(16, parseNonNegativeInt(map.get("threads"), "fullBackup.threads", 4))));
		config.setJournals(parseBoolean(map.get("journals"), true));
		config.setAttachments(parseBoolean(map.get("attachments"), true));
		config.setTimeEntries(parseBoolean(map.get("timeEntries"), true));
		config.setWiki(parseBoolean(map.get("wiki"), true));
		config.setAllRedmineProjects(parseBoolean(map.get("allRedmineProjects"), false));
		return config;
	}

	private int parseNonNegativeInt(Object value, String key, int defaultValue) {
		String text = value == null ? "" : expandEnvVars(value.toString()).trim();
		if (text.isEmpty()) {
			return defaultValue;
		}
		try {
			int number = Integer.parseInt(text);
			if (number >= 0) {
				return number;
			}
		} catch (NumberFormatException e) {
			// 下でエラーにする
		}
		throw new IllegalArgumentException(key + " は 0 以上の整数で指定してください: " + value);
	}

	private boolean parseBoolean(Object value, boolean defaultValue) {
		String text = value == null ? "" : expandEnvVars(value.toString()).trim();
		return text.isEmpty() ? defaultValue : Boolean.parseBoolean(text);
	}

	/**
	 * sync.files（同期するファイルの一覧）を解析します。
	 * <p>
	 * 1件だけなら文字列でも書けます。相対パスは設定ファイルのフォルダを基準に絶対パスへ変換します
	 * （クラスパスから読み込んだ場合はカレントディレクトリ基準のまま）。空欄の要素は無視します。
	 * ルートチケットの指定（{@code { path: ..., rootIssueId: 123 }}）はパスだけを返します。
	 * </p>
	 *
	 * @param value YAMLの値（null・文字列・リスト）
	 * @return ファイルパスの一覧（書いた順）
	 */
	List<String> parseFiles(Object value) {
		return parseFileEntries(value).stream().map(FileEntry::path).toList();
	}

	/**
	 * sync.files の1件（ファイルパスと、そのファイルのルートチケット）。
	 *
	 * @param path ファイルパス（相対パスは設定ファイルのフォルダ基準で絶対パスに変換済み）
	 * @param rootIssueId ルートチケットのID（指定なしは null）
	 */
	record FileEntry(String path, Long rootIssueId) {
	}

	/**
	 * sync.files（同期するファイルの一覧）を、ルートチケットの指定も含めて解析します。
	 * <p>
	 * 要素は文字列（パスのみ）か、{@code { path: "wbs-a.xlsx", rootIssueId: 123 }} の形式で書けます
	 * （{@code rootIssueId} の代わりに {@code rootIssue} も可。数値・数字の文字列のどちらでも可）。
	 * </p>
	 *
	 * @param value YAMLの値（null・文字列・リスト）
	 * @return ファイルの一覧（書いた順）
	 * @throws IllegalArgumentException パスがない・ルートチケットが数値でない場合
	 */
	List<FileEntry> parseFileEntries(Object value) {
		List<FileEntry> files = new ArrayList<>();
		if (value == null) {
			return files;
		}
		List<?> entries = value instanceof List<?> list ? list : List.of(value);
		for (Object entry : entries) {
			if (entry == null) {
				continue;
			}
			Object rawPath = entry;
			Long rootIssueId = null;
			if (entry instanceof Map<?, ?> map) {
				rawPath = map.get("path") != null ? map.get("path") : map.get("file");
				if (rawPath == null) {
					throw new IllegalArgumentException("sync.files の要素に path がありません: " + map);
				}
				Object rawRoot = map.get("rootIssueId") != null ? map.get("rootIssueId") : map.get("rootIssue");
				rootIssueId = parseRootIssueId(rawRoot, rawPath);
			}
			String file = expandEnvVars(rawPath.toString()).trim();
			if (file.isEmpty()) {
				continue;
			}
			Path path = Paths.get(file);
			if (!path.isAbsolute() && configBaseDir != null) {
				path = configBaseDir.resolve(path);
			}
			files.add(new FileEntry(path.isAbsolute() ? path.normalize().toString() : file, rootIssueId));
		}
		return files;
	}

	private Long parseRootIssueId(Object rawRoot, Object rawPath) {
		if (rawRoot == null) {
			return null;
		}
		String text = expandEnvVars(String.valueOf(rawRoot)).trim();
		if (text.startsWith("#")) {
			text = text.substring(1).trim();
		}
		if (text.isEmpty()) {
			return null;
		}
		try {
			long id = Long.parseLong(text);
			if (id <= 0) {
				throw new NumberFormatException(text);
			}
			return id;
		} catch (NumberFormatException ex) {
			throw new IllegalArgumentException("sync.files の rootIssueId はチケット番号（数値）で指定してください: "
					+ rawPath + " → " + rawRoot, ex);
		}
	}

	/**
	 * MapからColumnsConfigを解析します。
	 *
	 * @param map 列設定のMap
	 * @return 解析されたColumnsConfig
	 */
	@SuppressWarnings("unchecked")
	private ColumnsConfig parseColumnsConfig(Map<String, Object> map) {
		ColumnsConfig config = new ColumnsConfig();

		List<String> hierarchy = (List<String>) map.get("hierarchy");
		if (hierarchy != null) {
			config.setHierarchy(new ArrayList<>(hierarchy));
		}

		List<String> required = (List<String>) map.get("required");
		if (required != null) {
			config.setRequired(new ArrayList<>(required));
		}

		List<String> customFieldColumns = (List<String>) map.get("customFieldColumns");
		if (customFieldColumns != null) {
			config.setCustomFieldColumns(new ArrayList<>(customFieldColumns));
		}

		String ticketIdColumn = (String) map.get("ticketIdColumn");
		if (ticketIdColumn != null && !ticketIdColumn.isBlank()) {
			config.setTicketIdColumn(ticketIdColumn);
		}

		String trackerColumn = (String) map.get("trackerColumn");
		if (trackerColumn != null && !trackerColumn.isBlank()) {
			config.setTrackerColumn(trackerColumn);
		}

		String subjectColumn = (String) map.get("subjectColumn");
		if (subjectColumn != null && !subjectColumn.isBlank()) {
			config.setSubjectColumn(subjectColumn.trim());
		}

		String assigneeColumn = (String) map.get("assigneeColumn");
		if (assigneeColumn != null && !assigneeColumn.isBlank()) {
			config.setAssigneeColumn(assigneeColumn.trim());
		}

		String startActualColumn = (String) map.get("startActualColumn");
		if (startActualColumn != null && !startActualColumn.isBlank()) {
			config.setStartActualColumn(startActualColumn.trim());
		}

		String dueActualColumn = (String) map.get("dueActualColumn");
		if (dueActualColumn != null && !dueActualColumn.isBlank()) {
			config.setDueActualColumn(dueActualColumn.trim());
		}

		String startDateColumn = (String) map.get("startDateColumn");
		if (startDateColumn != null && !startDateColumn.isBlank()) {
			config.setStartDateColumn(startDateColumn);
		}

		String dueDateColumn = (String) map.get("dueDateColumn");
		if (dueDateColumn != null && !dueDateColumn.isBlank()) {
			config.setDueDateColumn(dueDateColumn);
		}

		String statusColumn = (String) map.get("statusColumn");
		if (statusColumn != null && !statusColumn.isBlank()) {
			config.setStatusColumn(statusColumn);
		}

		String progressColumn = (String) map.get("progressColumn");
		if (progressColumn != null && !progressColumn.isBlank()) {
			config.setProgressColumn(progressColumn);
		}

		String descriptionColumn = (String) map.get("descriptionColumn");
		if (descriptionColumn != null && !descriptionColumn.isBlank()) {
			config.setDescriptionColumn(descriptionColumn);
		}

		String lastSyncedAtColumn = (String) map.get("lastSyncedAtColumn");
		if (lastSyncedAtColumn != null && !lastSyncedAtColumn.isBlank()) {
			config.setLastSyncedAtColumn(lastSyncedAtColumn.trim());
		}

		String syncResultColumn = (String) map.get("syncResultColumn");
		if (syncResultColumn != null && !syncResultColumn.isBlank()) {
			config.setSyncResultColumn(syncResultColumn.trim());
		}

		String syncErrorColumn = (String) map.get("syncErrorColumn");
		if (syncErrorColumn != null && !syncErrorColumn.isBlank()) {
			config.setSyncErrorColumn(syncErrorColumn.trim());
		}

		Object fillDownHierarchy = map.get("fillDownHierarchy");
		if (fillDownHierarchy != null) {
			config.setFillDownHierarchy(Boolean.parseBoolean(fillDownHierarchy.toString().trim()));
		}

		return config;
	}

	/**
	 * シート・テーブルの指定（excel / users / groups）を解析します。
	 *
	 * @param value YAMLの値（nullなら指定なし）
	 * @return 設定（指定なしならnull）
	 */
	@SuppressWarnings("unchecked")
	private ExcelConfig parseExcelConfig(Object value) {
		if (!(value instanceof Map<?, ?>)) {
			return null;
		}
		Map<String, Object> excelMap = (Map<String, Object>) value;
		ExcelConfig excel = new ExcelConfig();
		if (excelMap.get("sheet") != null) {
			excel.setSheet(expandEnvVars(String.valueOf(excelMap.get("sheet"))).trim());
		}
		if (excelMap.get("table") != null) {
			excel.setTable(expandEnvVars(String.valueOf(excelMap.get("table"))).trim());
		}
		return excel;
	}

	/**
	 * MapからDeletionConfigを解析します。
	 *
	 * @param map 論理削除設定のMap
	 * @return 解析されたDeletionConfig
	 */
	private DeletionConfig parseDeletionConfig(Map<String, Object> map) {
		DeletionConfig config = new DeletionConfig();
		Object statusId = map.get("statusId");
		if (statusId != null) {
			String rawValue = expandEnvVars(String.valueOf(statusId)).trim();
			if (!rawValue.isEmpty()) {
				try {
					config.setStatusId(Integer.parseInt(rawValue));
				} catch (NumberFormatException ex) {
					throw new IllegalArgumentException("deletion.statusId must be numeric: " + rawValue, ex);
				}
			}
		}
		Object keepManual = map.get("keepManualIssues");
		if (keepManual != null) {
			String rawValue = expandEnvVars(String.valueOf(keepManual)).trim();
			if ("true".equalsIgnoreCase(rawValue)) {
				config.setKeepManualIssues(Boolean.TRUE);
			} else if ("false".equalsIgnoreCase(rawValue)) {
				config.setKeepManualIssues(Boolean.FALSE);
			} else if (!rawValue.isEmpty()) {
				throw new IllegalArgumentException("deletion.keepManualIssues must be true or false: " + rawValue);
			}
		}
		return config;
	}

	/**
	 * MapからTrackerConfigを解析します。
	 *
	 * @param map トラッカー設定のMap
	 * @return 解析されたTrackerConfig
	 */
	private TrackerConfig parseTrackerConfig(Map<String, Object> map) {
		TrackerConfig config = new TrackerConfig();
		config.setEnabled(Boolean.TRUE.equals(map.get("enabled")));
		config.setValue(expandEnvVars((String) map.get("value")));
		return config;
	}

	/**
	 * MapからStatusConfigを解析します。
	 *
	 * @param map ステータス設定のMap
	 * @return 解析されたStatusConfig
	 */
	private StatusConfig parseStatusConfig(Map<String, Object> map) {
		StatusConfig config = new StatusConfig();
		config.setEnabled(Boolean.TRUE.equals(map.get("enabled")));
		config.setMode(expandEnvVars((String) map.get("mode")));
		config.setFixed(expandEnvVars((String) map.get("fixed")));

		Map<String, Object> statusMap = (Map<String, Object>) map.get("statusMap");
		if (statusMap != null) {
			Map<String, String> expandedMap = new HashMap<>();
			for (Map.Entry<String, Object> entry : statusMap.entrySet()) {
				String key = expandEnvVars(entry.getKey());
				String value = expandEnvVars(String.valueOf(entry.getValue()));
				expandedMap.put(key, value);
			}
			config.setStatusMap(expandedMap);
		}
		return config;
	}

	/**
	 * 文字列内の環境変数を展開します。
	 * <p>
	 * ${VAR_NAME} 形式と ${VAR_NAME:default} 形式をサポートします。
	 * 存在しない環境変数はデフォルト値が指定されていない場合、空文字列に置換されます。
	 * </p>
	 *
	 * @param value 環境変数参照を含む可能性のある文字列
	 * @return 環境変数が展開された文字列。nullが渡された場合はnullを返す
	 */
	public String expandEnvVars(String value) {
		return expandEnv(value);
	}

	/**
	 * {@link #expandEnvVars(String)} の static 版（設定画面などで使用）。
	 *
	 * @param value 展開する文字列
	 * @return 展開後の文字列（null は null）
	 */
	public static String expandEnv(String value) {
		if (value == null) {
			return null;
		}

		Matcher matcher = ENV_VAR_PATTERN.matcher(value);
		StringBuilder result = new StringBuilder();

		while (matcher.find()) {
			String varName = matcher.group(1);
			String defaultValue = matcher.group(2);
			String envValue = System.getenv(varName);

			String replacement;
			if (envValue != null) {
				replacement = envValue;
			} else if (defaultValue != null) {
				replacement = defaultValue;
			} else {
				replacement = "";
			}

			matcher.appendReplacement(result, Matcher.quoteReplacement(replacement));
		}
		matcher.appendTail(result);

		return result.toString();
	}

	/**
	 * 指定された名前のプロジェクト設定を取得します。
	 *
	 * @param name プロジェクト名
	 * @return プロジェクト設定。見つからない場合は空のOptional
	 */
	public Optional<ProjectConfig> getProjectByName(String name) {
		return loadedProjects.stream()
				.filter(p -> name.equals(p.getName()))
				.findFirst();
	}

	/**
	 * デフォルトプロジェクトの設定を取得します。
	 *
	 * @return デフォルトプロジェクトの設定。設定されていない場合は空のOptional
	 */
	public Optional<ProjectConfig> getDefaultProject() {
		return loadedProjects.stream()
				.filter(ProjectConfig::isDefaultProject)
				.findFirst();
	}

	/**
	 * 読み込まれた全てのプロジェクト設定を取得します。
	 *
	 * @return プロジェクト設定のリスト（コピー）
	 */
	public List<ProjectConfig> getAllProjects() {
		return new ArrayList<>(loadedProjects);
	}

	/**
	 * プロジェクト設定のバリデーションを行います。
	 * <p>
	 * 以下の項目を検証します:
	 * <ul>
	 *   <li>プロジェクト名が設定されていること</li>
	 *   <li>Redmine設定が存在すること</li>
	 *   <li>RedmineのbaseUrlが設定されていること</li>
	 *   <li>RedmineのprojectIdが設定されていること</li>
	 * </ul>
	 * </p>
	 *
	 * @param config 検証するプロジェクト設定
	 * @throws IllegalArgumentException 必須フィールドが未設定の場合
	 */
	public void validate(ProjectConfig config) {
		List<String> errors = new ArrayList<>();

		if (config.getName() == null || config.getName().isBlank()) {
			errors.add("Project name is required");
		}

		if (config.getRedmine() == null) {
			errors.add("Redmine configuration is required");
		} else {
			if (config.getRedmine().getBaseUrl() == null || config.getRedmine().getBaseUrl().isBlank()) {
				errors.add("Redmine baseUrl is required");
			}
			if (config.getRedmine().getProjectId() == null || config.getRedmine().getProjectId().isBlank()) {
				errors.add("Redmine projectId is required");
			}
		}

		if (!errors.isEmpty()) {
			throw new IllegalArgumentException(
					"Invalid project configuration '" + config.getName() + "': " + String.join(", ", errors));
		}
	}

	/**
	 * 全体設定のバリデーションを行います。
	 * <p>
	 * プロジェクトが1つ以上設定されていることを検証します。
	 * </p>
	 *
	 * @throws IllegalArgumentException プロジェクトが設定されていない場合
	 */
	public void validateConfig() {
		if (loadedProjects.isEmpty()) {
			throw new IllegalArgumentException("At least one project must be configured");
		}
	}
}
