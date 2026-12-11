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
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import mozaki.redmineUpster.config.SyncConfigProperties;
import mozaki.redmineUpster.config.SyncConfigProperties.AutoCloseParentsConfig;
import mozaki.redmineUpster.config.SyncConfigProperties.StatusConfig;
import mozaki.redmineUpster.service.RedmineClient;
import mozaki.redmineUpster.service.RedmineClientFactory;
import mozaki.redmineUpster.service.SpreadsheetParser;
import mozaki.redmineUpster.service.SyncConfigService;
import mozaki.redmineUpster.service.TicketIdWriter;

/**
 * 親チケットの自動完了（sync.autoCloseParents）のテスト。
 */
class AutoCloseParentsTests {

	private static final long OPEN = 1L;
	private static final long IN_PROGRESS = 2L;
	private static final long DONE = 5L;
	private static final long DELETE_STATUS = 99L;
	private static final long ROOT = 50L;

	@TempDir
	Path tempDir;

	/** 疑似Redmineのチケット（チケットID → チケット情報） */
	private Map<Long, Map<String, Object>> redmine;
	private final AtomicLong nextId = new AtomicLong(100);
	/** ステータスを変更したチケットID → ステータスID（順番どおり） */
	private List<long[]> statusChanges;
	private RedmineClient client;
	private RedmineClientFactory factory;

	@BeforeEach
	void setUp() {
		redmine = new LinkedHashMap<>();
		statusChanges = new ArrayList<>();
		client = Mockito.mock(RedmineClient.class);
		when(client.getProjectId()).thenReturn("p");
		when(client.getBaseUrl()).thenReturn("http://redmine.local");
		Map<String, Long> statuses = new LinkedHashMap<>();
		statuses.put("新規", OPEN);
		statuses.put("進行中", IN_PROGRESS);
		statuses.put("終了", DONE);
		statuses.put("却下", DELETE_STATUS);
		when(client.listIssueStatuses()).thenReturn(statuses);
		when(client.listClosedIssueStatusIds()).thenReturn(Set.of(DONE, DELETE_STATUS));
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
			Object status = payload.get("status_id");
			redmine.put(id, issue(id, (String) payload.get("subject"),
					parent instanceof Number number ? number.longValue() : null,
					status instanceof Number number ? number.longValue() : OPEN));
			return id;
		});
		Mockito.doAnswer(invocation -> {
			Long id = invocation.getArgument(0);
			Map<String, Object> payload = invocation.getArgument(1);
			if (payload.get("status_id") instanceof Number number) {
				redmine.get(id).put("status", Map.of("id", number.longValue()));
				statusChanges.add(new long[] { id, number.longValue() });
			}
			if (payload.get("parent_issue_id") instanceof Number number) {
				redmine.get(id).put("parent", Map.of("id", number.longValue()));
			}
			return null;
		}).when(client).updateIssue(anyLong(), anyMap());
		factory = Mockito.mock(RedmineClientFactory.class);
		when(factory.createClient(any())).thenReturn(client);
	}

	private static Map<String, Object> issue(long id, String subject, Long parentId, long statusId) {
		Map<String, Object> issue = new HashMap<>();
		issue.put("id", id);
		issue.put("subject", subject);
		issue.put("tracker", Map.of("id", 2L));
		issue.put("status", Map.of("id", statusId));
		if (parentId != null) {
			issue.put("parent", Map.of("id", parentId));
		}
		return issue;
	}

	private Path csv(String header, String... lines) throws IOException {
		Path file = tempDir.resolve("a.csv");
		Files.writeString(file, header + "\n" + String.join("\n", lines) + "\n", StandardCharsets.UTF_8);
		return file;
	}

	private Path config(boolean autoClose, String... extra) throws IOException {
		List<String> lines = new ArrayList<>(List.of(
				"projects:",
				"  - name: t",
				"    default: true",
				"    redmine: { baseUrl: 'http://127.0.0.1:1', apiKey: k, projectId: p }",
				"    sync:",
				"      trackerMap: { タスク: 2 }",
				"      deletion: { statusId: " + DELETE_STATUS + " }",
				"      status: { enabled: true, mode: BY_DATES, statusMap: { 未着手: '1', 完了: '5' } }",
				"      columns:",
				"        hierarchy: [大分類, 中分類, タスク]"));
		if (autoClose) {
			lines.add("      autoCloseParents: { enabled: true }");
		}
		lines.addAll(List.of(extra));
		Path config = tempDir.resolve("sync-config.yml");
		Files.writeString(config, String.join("\n", lines) + "\n", StandardCharsets.UTF_8);
		return config;
	}

	private int run(Path config, boolean dryRun, Long rootIssueId) {
		SyncConfigService configService = new SyncConfigService(new SyncConfigProperties());
		SyncRunner runner = new SyncRunner(configService, new SpreadsheetParser(), new DiffCalculator(),
				new SyncExecutor(), factory, new TicketIdWriter(), new DirectorySync());
		return runner.runFiles(config.toString(), null, List.of(tempDir.resolve("a.csv").toString()), dryRun,
				tempDir.resolve("logs").toString(), false, false, null, null, null, rootIssueId);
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

	private long status(long id) {
		return IssueComparator.nestedId(redmine.get(id), "status");
	}

	private static final String HEADER = "チケットID,トラッカー,大分類,中分類,タスク,ステータス";

	@Test
	@DisplayName("子がすべて完了した親を、孫→子→親の順に再帰的に完了にし、ステータス列に書き戻す")
	void closesRecursively_andWritesBackStatus() throws IOException {
		redmine.put(1L, issue(1, "A", null, OPEN));
		redmine.put(2L, issue(2, "B", 1L, OPEN));
		redmine.put(3L, issue(3, "t1", 2L, OPEN));
		redmine.put(4L, issue(4, "t2", 2L, DONE));
		csv(HEADER, "1,タスク,A,,,", "2,タスク,A,B,,", "3,タスク,A,B,t1,完了", "4,タスク,A,B,t2,完了");

		int exit = run(config(true), false, null);

		assertThat(exit).isEqualTo(0);
		assertThat(status(2)).isEqualTo(DONE);
		assertThat(status(1)).isEqualTo(DONE);
		// 子（#2）を先に完了にしてから親（#1）
		List<Long> order = statusChanges.stream().filter(change -> change[1] == DONE).map(change -> change[0])
				.toList();
		assertThat(order).containsExactly(3L, 2L, 1L);
		assertThat(Files.readString(tempDir.resolve("a.csv"))).contains("1,タスク,A,,,完了")
				.contains("2,タスク,A,B,,完了");
		assertThat(tempDir.resolve("a.csv.bak")).exists();

		// 再実行しても、ステータス列の「完了」で完了のまま（開き直さない）
		statusChanges.clear();
		assertThat(run(config(true), false, null)).isEqualTo(0);
		assertThat(statusChanges).isEmpty();
	}

	@Test
	@DisplayName("同期結果・作成したID・自動で変えたステータスを1回で書き戻す（.bak は元ファイル）。自動で変えた行は「更新」")
	void writesStatusesWithResultsInOneWrite() throws IOException {
		redmine.put(1L, issue(1, "A", null, OPEN));
		redmine.put(2L, issue(2, "B", 1L, OPEN));
		redmine.put(3L, issue(3, "t1", 2L, DONE));
		String original = HEADER + "\n1,タスク,A,,,\n2,タスク,A,B,,\n3,タスク,A,B,t1,完了\n,タスク,A,B,t2,完了\n";
		Files.writeString(tempDir.resolve("a.csv"), original, StandardCharsets.UTF_8);

		assertThat(run(config(true), false, null)).isEqualTo(0);

		assertThat(status(1)).isEqualTo(DONE);
		assertThat(status(2)).isEqualTo(DONE);
		// .bak は1回だけ作る（元のファイルのまま）
		assertThat(Files.readString(tempDir.resolve("a.csv.bak"))).isEqualTo(original);
		List<String> lines = Files.readAllLines(tempDir.resolve("a.csv"));
		assertThat(lines.get(0)).isEqualTo(HEADER + ",最終同期日時,同期結果,エラー理由");
		assertThat(lines.get(1)).startsWith("1,タスク,A,,,完了,").endsWith(",更新,");
		assertThat(lines.get(2)).startsWith("2,タスク,A,B,,完了,").endsWith(",更新,");
		assertThat(lines.get(3)).startsWith("3,タスク,A,B,t1,完了,").endsWith(",変更なし,");
		assertThat(lines.get(4)).startsWith("100,タスク,A,B,t2,完了,").endsWith(",作成,");

		// 再実行ではすべて変更なし
		statusChanges.clear();
		assertThat(run(config(true), false, null)).isEqualTo(0);
		assertThat(statusChanges).isEmpty();
		assertThat(Files.readAllLines(tempDir.resolve("a.csv")).subList(1, 5))
				.allSatisfy(line -> assertThat(line).endsWith(",変更なし,"));
	}

	@Test
	@DisplayName("親チケットの自動完了に失敗した行は「エラー」と理由を書き、ステータス列は書き換えない")
	void autoCloseFailure_writesErrorToRow() throws IOException {
		redmine.put(1L, issue(1, "A", null, OPEN));
		redmine.put(2L, issue(2, "t1", 1L, DONE));
		csv(HEADER, "1,タスク,A,,,", "2,タスク,A,,t1,完了");
		Mockito.doThrow(new IllegalStateException("422 status invalid")).when(client).updateIssue(Mockito.eq(1L),
				anyMap());

		assertThat(run(config(true), false, null)).isEqualTo(1);

		List<String> lines = Files.readAllLines(tempDir.resolve("a.csv"));
		assertThat(lines.get(1)).startsWith("1,タスク,A,,,,").contains(",エラー,").contains("422 status invalid");
		assertThat(lines.get(2)).endsWith(",変更なし,");
	}

	@Test
	@DisplayName("Excelにない子チケット（Redmineだけのチケット）が未完了なら、親は完了にしない（進行中にする）")
	void redmineOnlyOpenChild_keepsParentOpen() throws IOException {
		redmine.put(1L, issue(1, "A", null, OPEN));
		redmine.put(2L, issue(2, "B", 1L, OPEN));
		redmine.put(3L, issue(3, "t1", 2L, DONE));
		csv(HEADER, "1,タスク,A,,,", "2,タスク,A,B,,", "3,タスク,A,B,t1,完了");
		// 論理削除の対象にならないよう、Excelにない子は別ファイル扱いにせず、論理削除を無効にした設定で確認する
		Path config = config(true).getParent().resolve("sync-config.yml");
		Files.writeString(config, Files.readString(config).replace("      deletion: { statusId: 99 }\n", ""));
		redmine.put(9L, issue(9, "手動", 2L, OPEN));

		int exit = run(config, false, null);

		assertThat(exit).isEqualTo(0);
		assertThat(status(2)).isEqualTo(IN_PROGRESS);
		assertThat(status(1)).isEqualTo(IN_PROGRESS);
	}

	private Path configWithoutDeletion(String... extra) throws IOException {
		Path config = config(true, extra);
		Files.writeString(config, Files.readString(config).replace("      deletion: { statusId: 99 }\n", ""));
		return config;
	}

	@Test
	@DisplayName("ignoreNotInExcel: true なら Excelにない未完了の子を無視して親を完了にし、その子は変更しない")
	void ignoreNotInExcel_closesParentDespiteOpenManualChild() throws IOException {
		redmine.put(1L, issue(1, "A", null, OPEN));
		redmine.put(2L, issue(2, "B", 1L, OPEN));
		redmine.put(3L, issue(3, "t1", 2L, DONE));
		redmine.put(9L, issue(9, "手動", 2L, OPEN));
		csv(HEADER, "1,タスク,A,,,", "2,タスク,A,B,,", "3,タスク,A,B,t1,完了");

		int exit = run(configWithoutDeletion("      autoCloseParents: { enabled: true, ignoreNotInExcel: true }"),
				false, null);

		assertThat(exit).isEqualTo(0);
		assertThat(status(2)).isEqualTo(DONE);
		assertThat(status(1)).isEqualTo(DONE);
		assertThat(status(9)).isEqualTo(OPEN);
		verify(client, never()).updateIssue(Mockito.eq(9L), anyMap());
	}

	@Test
	@DisplayName("ignoreNotInExcel: true でも、子がExcelにないチケットだけの親は完了にも進行中にもしない")
	void ignoreNotInExcel_parentWithOnlyManualChildren_untouched() throws IOException {
		redmine.put(1L, issue(1, "A", null, OPEN));
		redmine.put(2L, issue(2, "B", 1L, OPEN));
		redmine.put(8L, issue(8, "手動1", 2L, DONE));
		redmine.put(9L, issue(9, "手動2", 2L, IN_PROGRESS));
		csv(HEADER, "1,タスク,A,,,", "2,タスク,A,B,,");

		assertThat(run(configWithoutDeletion("      autoCloseParents: { enabled: true, ignoreNotInExcel: true }"),
				false, null)).isEqualTo(0);

		assertThat(status(2)).isEqualTo(OPEN);
		assertThat(status(1)).isEqualTo(OPEN);
		assertThat(statusChanges).isEmpty();

		// 既定（false）なら Redmine の子で判定して進行中にする
		assertThat(run(configWithoutDeletion(), false, null)).isEqualTo(0);
		assertThat(status(2)).isEqualTo(IN_PROGRESS);
		assertThat(status(1)).isEqualTo(IN_PROGRESS);
		assertThat(status(8)).isEqualTo(DONE);
		assertThat(status(9)).isEqualTo(IN_PROGRESS);
	}

	@Test
	@DisplayName("ignoreNotInExcel: true では、sync.files の同期しないファイルにあるチケットは子の判定に使う")
	void ignoreNotInExcel_countsListedFileTickets() throws IOException {
		redmine.put(1L, issue(1, "A", null, OPEN));
		redmine.put(3L, issue(3, "t1", 1L, DONE));
		redmine.put(4L, issue(4, "t2", 1L, OPEN));
		csv(HEADER, "1,タスク,A,,,", "3,タスク,A,,t1,完了");
		Files.writeString(tempDir.resolve("b.csv"), HEADER + "\n4,タスク,A,,t2,\n", StandardCharsets.UTF_8);
		Path config = configWithoutDeletion("      autoCloseParents: { enabled: true, ignoreNotInExcel: true }",
				"      files: [a.csv, b.csv]");
		// b.csv は「A」の行がなく検証エラーになるため、仮想親を有効にして読めるようにする
		Files.writeString(config, Files.readString(config) + "      virtualParents: { enabled: true, trackerId: 2 }\n");

		assertThat(run(config, false, null)).isEqualTo(0);

		// b.csv の #4 が未完了なので完了にしない（完了の子 #3 があるので進行中）
		assertThat(status(1)).isEqualTo(IN_PROGRESS);
		assertThat(status(4)).isEqualTo(OPEN);
	}

	@Test
	@DisplayName("子に進行中のチケットがあれば、新規の親を再帰的に進行中にし、ステータス列に書き戻す")
	void inProgressChild_startsParentsRecursively() throws IOException {
		redmine.put(1L, issue(1, "A", null, OPEN));
		redmine.put(2L, issue(2, "B", 1L, OPEN));
		redmine.put(3L, issue(3, "t1", 2L, OPEN));
		redmine.put(4L, issue(4, "t2", 2L, OPEN));
		redmine.put(5L, issue(5, "C", 1L, DONE));
		csv(HEADER, "1,タスク,A,,,", "2,タスク,A,B,,", "3,タスク,A,B,t1,進行中", "4,タスク,A,B,t2,", "5,タスク,A,C,,完了");

		int exit = run(config(true), false, null);

		assertThat(exit).isEqualTo(0);
		assertThat(status(2)).isEqualTo(IN_PROGRESS);
		assertThat(status(1)).isEqualTo(IN_PROGRESS);
		assertThat(status(4)).isEqualTo(OPEN);
		assertThat(Files.readString(tempDir.resolve("a.csv"))).contains("1,タスク,A,,,進行中")
				.contains("2,タスク,A,B,,進行中");

		statusChanges.clear();
		assertThat(run(config(true), false, null)).isEqualTo(0);
		assertThat(statusChanges).isEmpty();
	}

	@Test
	@DisplayName("inProgress: false なら親を進行中にしない。完了・進行中の親を新規に戻さない")
	void inProgressDisabled_andNoDowngrade() throws IOException {
		redmine.put(1L, issue(1, "A", null, OPEN));
		redmine.put(2L, issue(2, "t1", 1L, IN_PROGRESS));
		redmine.put(3L, issue(3, "B", null, IN_PROGRESS));
		redmine.put(4L, issue(4, "t2", 3L, OPEN));
		csv(HEADER, "1,タスク,A,,,", "2,タスク,A,,t1,進行中", "3,タスク,B,,,", "4,タスク,B,,t2,");
		Path config = config(false, "      autoCloseParents: { enabled: true, inProgress: false }");

		assertThat(run(config, false, null)).isEqualTo(0);
		assertThat(status(1)).isEqualTo(OPEN);

		Path enabled = config(true);
		assertThat(run(enabled, false, null)).isEqualTo(0);
		assertThat(status(1)).isEqualTo(IN_PROGRESS);
		assertThat(status(3)).isEqualTo(IN_PROGRESS);
	}

	@Test
	@DisplayName("Excelから消えて論理削除（終了ステータス）した子は完了として数える")
	void logicallyDeletedChild_countsAsClosed() throws IOException {
		redmine.put(1L, issue(1, "A", null, OPEN));
		redmine.put(2L, issue(2, "t1", 1L, DONE));
		redmine.put(3L, issue(3, "t2", 1L, OPEN));
		csv(HEADER, "1,タスク,A,,,", "2,タスク,A,,t1,完了");

		int exit = run(config(true), false, null);

		assertThat(exit).isEqualTo(0);
		assertThat(status(3)).isEqualTo(DELETE_STATUS);
		assertThat(status(1)).isEqualTo(DONE);
	}

	@Test
	@DisplayName("設定が無効（既定）なら親は完了にしない")
	void disabled_noAutoClose() throws IOException {
		redmine.put(1L, issue(1, "A", null, OPEN));
		redmine.put(2L, issue(2, "t1", 1L, DONE));
		csv(HEADER, "1,タスク,A,,,", "2,タスク,A,,t1,完了");

		int exit = run(config(false), false, null);

		assertThat(exit).isEqualTo(0);
		assertThat(status(1)).isEqualTo(OPEN);
		verify(client, never()).listClosedIssueStatusIds();
	}

	@Test
	@DisplayName("dry-run では、作成予定のチケットも含めて完了にする親をログに出すだけで、変更・書き戻しはしない")
	void dryRun_logsOnly() throws IOException {
		redmine.put(1L, issue(1, "A", null, OPEN));
		redmine.put(2L, issue(2, "B", 1L, OPEN));
		redmine.put(3L, issue(3, "t1", 2L, OPEN));
		Path file = csv(HEADER, "1,タスク,A,,,", "2,タスク,A,B,,", "3,タスク,A,B,t1,完了", ",タスク,A,B,t2,完了");
		String before = Files.readString(file);

		int exit = run(config(true), true, null);

		assertThat(exit).isEqualTo(0);
		verify(client, never()).createIssue(anyMap());
		verify(client, never()).updateIssue(anyLong(), anyMap());
		assertThat(Files.readString(file)).isEqualTo(before);
		assertThat(logText()).contains("DRY_RUN AUTO_CLOSE #2 「B」").contains("DRY_RUN AUTO_CLOSE #1 「A」");
	}

	@Test
	@DisplayName("ルートチケットは子がすべて完了しても完了にしない")
	void rootIssue_notClosed() throws IOException {
		redmine.put(ROOT, issue(ROOT, "ルート", null, OPEN));
		redmine.put(1L, issue(1, "A", ROOT, OPEN));
		redmine.put(2L, issue(2, "t1", 1L, DONE));
		csv(HEADER, "1,タスク,A,,,", "2,タスク,A,,t1,完了");

		int exit = run(config(true), false, ROOT);

		assertThat(exit).isEqualTo(0);
		assertThat(status(1)).isEqualTo(DONE);
		assertThat(status(ROOT)).isEqualTo(OPEN);
	}

	@Test
	@DisplayName("ステータス列がなくても親を完了にし、空欄のステータスで開き直さない")
	void noStatusColumn_closesAndKeepsClosed() throws IOException {
		redmine.put(1L, issue(1, "A", null, OPEN));
		redmine.put(2L, issue(2, "t1", 1L, DONE));
		Path file = csv("チケットID,トラッカー,大分類,中分類,タスク,完了実績", "1,タスク,A,,,", "2,タスク,A,,t1,2026/10/01");
		Path config = config(true);
		Files.writeString(config, Files.readString(config).replace("hierarchy: [大分類, 中分類, タスク]",
				"hierarchy: [大分類, 中分類, タスク]\n        dueActualColumn: 完了実績"));

		assertThat(run(config, false, null)).isEqualTo(0);
		assertThat(status(1)).isEqualTo(DONE);
		assertThat(Files.readString(file)).doesNotContain("完了\n");

		statusChanges.clear();
		assertThat(run(config, false, null)).isEqualTo(0);
		assertThat(statusChanges).isEmpty();
	}

	@Test
	@DisplayName("完了にするステータス: 既定は statusMap の「完了」、設定した名前・ID、終了ステータスでなければエラー")
	void resolveTarget() {
		StatusConfig statusConfig = new StatusConfig();
		statusConfig.setStatusMap(Map.of("完了", "5"));
		Map<String, Long> statuses = new LinkedHashMap<>();
		statuses.put("新規", 1L);
		statuses.put("進行中", 2L);
		statuses.put("終了", 5L);
		statuses.put("却下", 99L);
		Set<Long> closed = Set.of(5L, 99L);

		assertThat(ParentAutoCloser.resolveTarget(new AutoCloseParentsConfig(), statusConfig, statuses, closed))
				.isEqualTo(new ParentAutoCloser.TargetStatus(5L, "完了"));
		assertThat(ParentAutoCloser.resolveTarget(new AutoCloseParentsConfig(), null, statuses, closed))
				.isEqualTo(new ParentAutoCloser.TargetStatus(5L, "終了"));
		AutoCloseParentsConfig byName = new AutoCloseParentsConfig();
		byName.setStatus("却下");
		assertThat(ParentAutoCloser.resolveTarget(byName, statusConfig, statuses, closed))
				.isEqualTo(new ParentAutoCloser.TargetStatus(99L, "却下"));
		AutoCloseParentsConfig open = new AutoCloseParentsConfig();
		open.setStatus("新規");
		assertThatThrownBy(() -> ParentAutoCloser.resolveTarget(open, statusConfig, statuses, closed))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("終了したチケット扱い");

		assertThat(ParentAutoCloser.newStatusId(statuses, closed)).isEqualTo(1L);
		assertThat(ParentAutoCloser.resolveInProgress(new AutoCloseParentsConfig(), statusConfig, statuses, closed))
				.isEqualTo(new ParentAutoCloser.TargetStatus(2L, "進行中"));
		AutoCloseParentsConfig closedInProgress = new AutoCloseParentsConfig();
		closedInProgress.setInProgressStatus("終了");
		assertThatThrownBy(() -> ParentAutoCloser.resolveInProgress(closedInProgress, statusConfig, statuses, closed))
				.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	@DisplayName("設定 autoCloseParents を読み込む")
	void config_parsed() throws IOException {
		Path config = config(false,
				"      autoCloseParents: { enabled: true, status: 完了, inProgressStatus: 進行中, inProgress: false,"
						+ " ignoreNotInExcel: true }");
		SyncConfigService service = new SyncConfigService(new SyncConfigProperties());
		service.loadConfig(config.toString());

		AutoCloseParentsConfig autoClose = service.getProjectByName("t").orElseThrow().getSync().getAutoCloseParents();
		assertThat(autoClose.isEnabled()).isTrue();
		assertThat(autoClose.getStatus()).isEqualTo("完了");
		assertThat(autoClose.getInProgressStatus()).isEqualTo("進行中");
		assertThat(autoClose.isInProgress()).isFalse();
		assertThat(autoClose.isIgnoreNotInExcel()).isTrue();
		assertThat(new AutoCloseParentsConfig().isInProgress()).isTrue();
		assertThat(new AutoCloseParentsConfig().isIgnoreNotInExcel()).isFalse();
	}

	// ---------------------------------------------------------------- 仮想親を作成するときのステータス

	private int runForce(Path config) {
		SyncConfigService configService = new SyncConfigService(new SyncConfigProperties());
		SyncRunner runner = new SyncRunner(configService, new SpreadsheetParser(), new DiffCalculator(),
				new SyncExecutor(), factory, new TicketIdWriter(), new DirectorySync());
		return runner.runFiles(config.toString(), null, List.of(tempDir.resolve("a.csv").toString()), false,
				tempDir.resolve("logs").toString(), false, true, null, null, null, null);
	}

	@SuppressWarnings({ "unchecked", "rawtypes" })
	private List<Map<String, Object>> virtualCreates() {
		ArgumentCaptor<Map> captor = ArgumentCaptor.forClass(Map.class);
		verify(client, Mockito.atLeast(0)).createIssue(captor.capture());
		return ((List<Map<String, Object>>) (List) captor.getAllValues()).stream()
				.filter(payload -> VirtualParentMatcher.MARKER.equals(payload.get("description"))).toList();
	}

	private static String virtualParents(String status) {
		return "      virtualParents: { enabled: true, trackerId: 2" + (status != null ? ", status: " + status : "")
				+ " }";
	}

	@Test
	@DisplayName("sync.virtualParents.status: 仮想親の作成時だけ指定のステータスを送り、更新では送らない")
	@SuppressWarnings({ "unchecked", "rawtypes" })
	void virtualParentStatus_sentOnCreateOnly() throws IOException {
		csv(HEADER, ",タスク,A,B,t1,未着手");
		Path config = config(false, virtualParents("進行中"));

		assertThat(run(config, false, null)).isEqualTo(0);
		List<Map<String, Object>> creates = virtualCreates();
		assertThat(creates).hasSize(2).allSatisfy(payload -> assertThat(payload.get("status_id"))
				.isEqualTo(IN_PROGRESS));
		assertThat(logText()).contains("status_id=" + IN_PROGRESS);

		// 既存の仮想親を手動で変えても、更新（強制更新を含む）ではステータスを送らない
		redmine.values().stream().filter(issue -> !"t1".equals(issue.get("subject")))
				.forEach(issue -> issue.put("status", Map.of("id", OPEN)));
		Mockito.clearInvocations(client);
		assertThat(runForce(config)).isEqualTo(0);
		verify(client, never()).createIssue(anyMap());
		ArgumentCaptor<Long> ids = ArgumentCaptor.forClass(Long.class);
		ArgumentCaptor<Map> payloads = ArgumentCaptor.forClass(Map.class);
		verify(client, Mockito.atLeastOnce()).updateIssue(ids.capture(), payloads.capture());
		for (int i = 0; i < ids.getAllValues().size(); i++) {
			if (!"t1".equals(redmine.get(ids.getAllValues().get(i)).get("subject"))) {
				assertThat((Map<String, Object>) payloads.getAllValues().get(i)).doesNotContainKey("status_id");
			}
		}
		redmine.values().stream().filter(issue -> !"t1".equals(issue.get("subject")))
				.forEach(issue -> assertThat(IssueComparator.nestedId(issue, "status")).isEqualTo(OPEN));
	}

	@Test
	@DisplayName("sync.virtualParents.status 未設定なら仮想親の作成時もステータスを送らない（Redmine の既定）")
	void virtualParentStatus_omitted() throws IOException {
		csv(HEADER, ",タスク,A,B,t1,未着手");
		assertThat(run(config(false, virtualParents(null)), false, null)).isEqualTo(0);
		assertThat(virtualCreates()).hasSize(2).allSatisfy(payload -> assertThat(payload).doesNotContainKey(
				"status_id"));
	}

	@Test
	@DisplayName("sync.virtualParents.status は statusMap の名前・ステータスIDでも指定でき、Redmine にない値は書き込む前に検証エラー")
	void virtualParentStatus_resolutionAndUnknown() throws IOException {
		csv(HEADER, ",タスク,A,B,t1,未着手");
		assertThat(run(config(false, virtualParents("未着手")), true, null)).isEqualTo(0);
		assertThat(logText()).contains("Virtual Parent Status: 未着手 (status_id=" + OPEN);

		assertThat(run(config(false, virtualParents("存在しない")), false, null)).isEqualTo(1);
		assertThat(logText()).contains("sync.virtualParents.status「存在しない」が Redmine のステータスにありません");
		assertThat(run(config(false, virtualParents("12345")), false, null)).isEqualTo(1);
		assertThat(logText()).contains("sync.virtualParents.status「12345」");
		verify(client, never()).createIssue(anyMap());
		verify(client, never()).updateIssue(anyLong(), anyMap());
		assertThat(redmine).isEmpty();
	}

	@Test
	@DisplayName("dry-run の自動完了は、作成予定の仮想親を指定のステータスとして判定する（終了なら完了済み扱い）")
	void virtualParentStatus_dryRunAutoClose() throws IOException {
		redmine.put(1L, issue(1, "A", null, OPEN));
		csv(HEADER, "1,タスク,A,,,", ",タスク,A,B,t1,完了");

		assertThat(run(config(true, virtualParents("終了")), true, null)).isEqualTo(0);
		String log = logText();
		assertThat(log).contains("DRY_RUN CREATE (仮想親) [A > B]").contains("status_id=" + DONE)
				.contains("DRY_RUN AUTO_CLOSE #1 「A」");
		assertThat(log.lines().filter(line -> line.contains("DRY_RUN AUTO_CLOSE")))
				.noneMatch(line -> line.contains("「B」"));
		verify(client, never()).createIssue(anyMap());
	}
}
