package mozaki.redmineUpster.cli;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.http.HttpStatus;

import mozaki.redmineUpster.config.SyncConfigProperties;
import mozaki.redmineUpster.service.RedmineClient;
import mozaki.redmineUpster.service.RedmineClientFactory;
import mozaki.redmineUpster.service.SpreadsheetParser;
import mozaki.redmineUpster.service.SyncConfigService;
import mozaki.redmineUpster.service.TicketIdWriter;
import mozaki.redmineUpster.settings.SettingsDocument;

/**
 * Redmineで手動作成したチケットを論理削除しない設定（sync.deletion.keepManualIssues）のテスト。
 */
class KeepManualIssuesTests {

	private static final long DELETE_STATUS = 99L;
	private static final long ROOT = 50L;
	/** API キーのユーザー */
	private static final long TOOL_USER = 1L;
	/** Redmine の画面で手動作成したユーザー */
	private static final long HUMAN_USER = 7L;

	@TempDir
	Path tempDir;

	private Map<Long, Map<String, Object>> redmine;
	private final AtomicLong nextId = new AtomicLong(100);
	private List<Long> deleted;
	private RedmineClient client;
	private RedmineClientFactory factory;

	@BeforeEach
	void setUp() {
		redmine = new LinkedHashMap<>();
		deleted = new ArrayList<>();
		client = Mockito.mock(RedmineClient.class);
		when(client.getProjectId()).thenReturn("p");
		when(client.getBaseUrl()).thenReturn("http://redmine.local");
		when(client.getCurrentUserId()).thenReturn(TOOL_USER);
		when(client.listProjectIssues()).thenAnswer(invocation -> {
			Map<Long, Map<String, Object>> copy = new LinkedHashMap<>();
			redmine.forEach((id, issue) -> copy.put(id, new HashMap<>(issue)));
			return copy;
		});
		RedmineStubs.stubIssueTree(client, () -> redmine);
		when(client.createIssue(anyMap())).thenAnswer(invocation -> {
			Map<String, Object> payload = invocation.getArgument(0);
			long id = nextId.getAndIncrement();
			Object parent = payload.get("parent_issue_id");
			redmine.put(id, issue(id, (String) payload.get("subject"), ((Number) payload.get("tracker_id")).longValue(),
					parent instanceof Number number ? number.longValue() : null, TOOL_USER));
			return id;
		});
		Mockito.doAnswer(invocation -> {
			Long id = invocation.getArgument(0);
			Map<String, Object> payload = invocation.getArgument(1);
			Object status = payload.get("status_id");
			if (status instanceof Number number && number.longValue() == DELETE_STATUS) {
				deleted.add(id);
				redmine.get(id).put("status", Map.of("id", DELETE_STATUS));
			}
			return null;
		}).when(client).updateIssue(anyLong(), anyMap());
		factory = Mockito.mock(RedmineClientFactory.class);
		when(factory.createClient(any())).thenReturn(client);
	}

	private static Map<String, Object> issue(long id, String subject, long trackerId, Long parentId, Long authorId) {
		Map<String, Object> issue = new HashMap<>();
		issue.put("id", id);
		issue.put("subject", subject);
		issue.put("tracker", Map.of("id", trackerId));
		issue.put("status", Map.of("id", 1L));
		if (parentId != null) {
			issue.put("parent", Map.of("id", parentId));
		}
		if (authorId != null) {
			issue.put("author", Map.of("id", authorId, "name", authorId == TOOL_USER ? "ツール" : "山田 太郎"));
		}
		return issue;
	}

	private Path csv(String name, String... lines) throws IOException {
		Path file = tempDir.resolve(name);
		Files.writeString(file, "チケットID,トラッカー,大分類,タスク\n" + String.join("\n", lines) + "\n",
				StandardCharsets.UTF_8);
		return file;
	}

	private Path config(String keepManualIssues, String... files) throws IOException {
		List<String> lines = new ArrayList<>(List.of(
				"projects:",
				"  - name: t",
				"    default: true",
				"    redmine: { baseUrl: 'http://127.0.0.1:1', apiKey: k, projectId: p }",
				"    sync:",
				"      trackerMap: { サマリ: 6, タスク: 2 }",
				"      deletion:",
				"        statusId: " + DELETE_STATUS));
		if (keepManualIssues != null) {
			lines.add("        keepManualIssues: " + keepManualIssues);
		}
		lines.add("      columns:");
		lines.add("        hierarchy: [大分類, タスク]");
		if (files.length > 0) {
			lines.add("      files:");
			for (String file : files) {
				lines.add("        - " + file);
			}
		}
		Path config = tempDir.resolve("sync-config.yml");
		Files.writeString(config, String.join("\n", lines) + "\n", StandardCharsets.UTF_8);
		return config;
	}

	private int run(Path config, List<String> files, boolean dryRun) {
		SyncConfigService configService = new SyncConfigService(new SyncConfigProperties());
		SyncRunner runner = new SyncRunner(configService, new SpreadsheetParser(), new DiffCalculator(),
				new SyncExecutor(), factory, new TicketIdWriter(), new DirectorySync());
		return runner.runFiles(config.toString(), null, files, dryRun, tempDir.resolve("logs").toString(), false,
				false, null, null, null, null);
	}

	private String file(String name) {
		return tempDir.resolve(name).toString();
	}

	private String logText() throws IOException {
		StringBuilder text = new StringBuilder();
		try (Stream<Path> logs = Files.list(tempDir.resolve("logs"))) {
			for (Path log : logs.toList()) {
				text.append(Files.readString(log));
			}
		}
		return text.toString();
	}

	/** Excel にある1件・ツールで作成して Excel から消した1件・手動作成の1件・作成者不明の1件 */
	private void standardIssues() {
		redmine.put(1L, issue(1, "A", 6, null, TOOL_USER));
		redmine.put(2L, issue(2, "消した行", 2, 1L, TOOL_USER));
		redmine.put(3L, issue(3, "手動", 2, 1L, HUMAN_USER));
		redmine.put(4L, issue(4, "作成者不明", 2, 1L, null));
	}

	@Test
	@DisplayName("設定なし（既定）は従来どおり手動作成したチケットも論理削除し、/users/current.json は呼ばない")
	void off_manualIssuesDeleted() throws IOException {
		standardIssues();
		csv("a.csv", "1,サマリ,A,");

		int exit = run(config(null), List.of(file("a.csv")), false);

		assertThat(exit).isEqualTo(0);
		assertThat(deleted).containsExactlyInAnyOrder(2L, 3L, 4L);
		verify(client, never()).getCurrentUserId();
		assertThat(logText()).contains("Redmineで手動作成したチケットも含みます");
	}

	@Test
	@DisplayName("keepManualIssues: true なら手動作成・作成者不明のチケットは残し、ツールで作成したものだけ論理削除する")
	void on_manualIssuesKept() throws IOException {
		standardIssues();
		csv("a.csv", "1,サマリ,A,");

		int exit = run(config("true"), List.of(file("a.csv")), false);

		assertThat(exit).isEqualTo(0);
		assertThat(deleted).containsExactly(2L);
		verify(client, Mockito.times(1)).getCurrentUserId();
		String log = logText();
		assertThat(log).contains("論理削除の対象外（Redmineで手動作成）: #3 手動（作成者: 山田 太郎）")
				.contains("論理削除の対象外（Redmineで手動作成）: #4 作成者不明（作成者: 不明）")
				.contains("論理削除の対象外（Redmineで手動作成）: 2件")
				.doesNotContain("Redmineで手動作成したチケットも含みます");
	}

	@Test
	@DisplayName("dry-run でも同じ対象外のログを出し、ツールで作成したものだけ DRY_RUN LOGICAL_DELETE になる")
	void on_dryRun() throws IOException {
		standardIssues();
		csv("a.csv", "1,サマリ,A,");

		int exit = run(config("true"), List.of(file("a.csv")), true);

		assertThat(exit).isEqualTo(0);
		verify(client, never()).updateIssue(anyLong(), anyMap());
		String log = logText();
		assertThat(log).contains("論理削除の対象外（Redmineで手動作成）: #3 手動")
				.contains("DRY_RUN LOGICAL_DELETE #2")
				.doesNotContain("DRY_RUN LOGICAL_DELETE #3");
	}

	@Test
	@DisplayName("ルートチケットの配下に限定した論理削除でも、手動作成したチケットは残す")
	void on_rootScope() throws IOException {
		redmine.put(ROOT, issue(ROOT, "ルート", 6, null, HUMAN_USER));
		redmine.put(1L, issue(1, "A", 6, ROOT, TOOL_USER));
		redmine.put(2L, issue(2, "消した行", 2, 1L, TOOL_USER));
		redmine.put(3L, issue(3, "手動", 2, 1L, HUMAN_USER));
		redmine.put(9L, issue(9, "ルートの外", 2, null, TOOL_USER));
		csv("a.csv", "1,サマリ,A,");

		int exit = run(config("true", "{ path: a.csv, rootIssueId: " + ROOT + " }"), List.of(file("a.csv")), false);

		assertThat(exit).isEqualTo(0);
		assertThat(deleted).containsExactly(2L);
	}

	@Test
	@DisplayName("複数ファイルの同期でも、どのファイルにもないツール作成分だけ論理削除する")
	void on_multiFile() throws IOException {
		redmine.put(1L, issue(1, "A", 6, null, TOOL_USER));
		redmine.put(2L, issue(2, "B", 6, null, TOOL_USER));
		redmine.put(3L, issue(3, "消した行", 2, 1L, TOOL_USER));
		redmine.put(4L, issue(4, "手動", 2, 2L, HUMAN_USER));
		csv("a.csv", "1,サマリ,A,");
		csv("b.csv", "2,サマリ,B,");

		int exit = run(config("true", "a.csv", "b.csv"), List.of(file("a.csv")), false);

		assertThat(exit).isEqualTo(0);
		assertThat(deleted).containsExactly(3L);
	}

	@Test
	@DisplayName("API キーのユーザーを取得できなければ、安全のため論理削除を行わない")
	void on_currentUserFailure_noLogicalDelete() throws IOException {
		standardIssues();
		when(client.getCurrentUserId()).thenThrow(new HttpClientErrorException(HttpStatus.UNAUTHORIZED));
		csv("a.csv", "1,サマリ,A,");

		int exit = run(config("true"), List.of(file("a.csv")), false);

		assertThat(exit).isEqualTo(0);
		assertThat(deleted).isEmpty();
		assertThat(logText()).contains("API キーのユーザーを取得できないため");
	}

	@Test
	@DisplayName("論理削除の候補がなければ /users/current.json は呼ばない")
	void on_noCandidates_noLookup() throws IOException {
		redmine.put(1L, issue(1, "A", 6, null, TOOL_USER));
		csv("a.csv", "1,サマリ,A,");

		int exit = run(config("true"), List.of(file("a.csv")), false);

		assertThat(exit).isEqualTo(0);
		verify(client, never()).getCurrentUserId();
	}

	@Test
	@DisplayName("keepManualIssues は true/false（文字列も可）で、それ以外はエラー")
	void config_parsing() throws IOException {
		SyncConfigService service = new SyncConfigService(new SyncConfigProperties());
		service.loadConfig(config("true").toString());
		assertThat(service.getProjectByName("t").orElseThrow().getSync().getDeletion().getKeepManualIssues()).isTrue();

		service = new SyncConfigService(new SyncConfigProperties());
		service.loadConfig(config("\"false\"").toString());
		assertThat(service.getProjectByName("t").orElseThrow().getSync().getDeletion().getKeepManualIssues()).isFalse();

		service = new SyncConfigService(new SyncConfigProperties());
		service.loadConfig(config(null).toString());
		assertThat(service.getProjectByName("t").orElseThrow().getSync().getDeletion().getKeepManualIssues()).isNull();

		Path invalid = config("yes-please");
		SyncConfigService invalidService = new SyncConfigService(new SyncConfigProperties());
		assertThatThrownBy(() -> invalidService.loadConfig(invalid.toString()))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("keepManualIssues");
	}

	@Test
	@DisplayName("設定画面の読み書き: keepManualIssues を保存して読み込め、オフ（既定）でキーが消える")
	void settingsDocument_roundTrip() throws Exception {
		Path path = config(null);
		SettingsDocument doc = SettingsDocument.load(path);
		Map<String, Object> project = doc.projects().get(0);
		assertThat(SettingsDocument.getBoolean(project, "sync.deletion.keepManualIssues", false)).isFalse();
		SettingsDocument.setBoolean(project, "sync.deletion.keepManualIssues", true, false);
		assertThat(doc.validate()).isEmpty();
		doc.save();
		String saved = Files.readString(path, StandardCharsets.UTF_8);
		assertThat(saved).containsSubsequence("statusId: " + DELETE_STATUS, "keepManualIssues: true");
		SyncConfigService service = new SyncConfigService(new SyncConfigProperties());
		service.loadConfig(path.toString());
		assertThat(service.getProjectByName("t").orElseThrow().getSync().getDeletion().getKeepManualIssues()).isTrue();
		assertThat(SettingsDocument.getBoolean(SettingsDocument.load(path).projects().get(0),
				"sync.deletion.keepManualIssues", false)).isTrue();

		SettingsDocument.setBoolean(project, "sync.deletion.keepManualIssues", false, false);
		doc.save();
		assertThat(Files.readString(path, StandardCharsets.UTF_8)).doesNotContain("keepManualIssues");
	}
}
