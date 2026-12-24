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
import java.util.HashSet;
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
import org.mockito.Mockito;

import mozaki.redmineUpster.config.SyncConfigProperties;
import mozaki.redmineUpster.config.SyncConfigProperties.ReopenParentsConfig;
import mozaki.redmineUpster.config.SyncConfigProperties.StatusConfig;
import mozaki.redmineUpster.service.RedmineClient;
import mozaki.redmineUpster.service.RedmineClientFactory;
import mozaki.redmineUpster.service.SpreadsheetParser;
import mozaki.redmineUpster.service.SyncConfigService;
import mozaki.redmineUpster.service.TicketIdWriter;

/**
 * 完了済みの親チケットの再オープン（sync.reopenParents）のテスト。
 * <p>
 * 疑似Redmineは本物と同じく、完了した親への未完了の子の追加・更新と、完了した祖先があるチケットの再オープンを拒否します。
 * </p>
 */
class ReopenParentsTests {

	private static final long OPEN = 1L;
	private static final long IN_PROGRESS = 2L;
	private static final long DONE = 5L;
	private static final long DELETE_STATUS = 99L;
	private static final long ROOT = 50L;
	private static final Set<Long> CLOSED = Set.of(DONE, DELETE_STATUS);

	private static final String HEADER = "チケットID,トラッカー,大分類,中分類,タスク,ステータス";
	private static final String REOPEN = "      reopenParents: { enabled: true }";
	private static final String AUTO_CLOSE = "      autoCloseParents: { enabled: true }";
	private static final String VIRTUAL = "      virtualParents: { enabled: true, trackerId: 2 }";

	@TempDir
	Path tempDir;

	/** 疑似Redmineのチケット（チケットID → チケット情報） */
	private Map<Long, Map<String, Object>> redmine;
	private final AtomicLong nextId = new AtomicLong(100);
	/** 成功した書き込み（"POST 件名" / "PUT ID status=ID"） */
	private List<String> writes;
	/** ステータスの変更を（エラーにせず）無視するチケット。ワークフローで許可されない変更に相当 */
	private Set<Long> ignoreStatusChange;
	private RedmineClient client;
	private RedmineClientFactory factory;

	@BeforeEach
	void setUp() {
		redmine = new LinkedHashMap<>();
		writes = new ArrayList<>();
		ignoreStatusChange = new HashSet<>();
		client = Mockito.mock(RedmineClient.class);
		when(client.getProjectId()).thenReturn("p");
		when(client.getBaseUrl()).thenReturn("http://redmine.local");
		Map<String, Long> statuses = new LinkedHashMap<>();
		statuses.put("新規", OPEN);
		statuses.put("進行中", IN_PROGRESS);
		statuses.put("終了", DONE);
		statuses.put("却下", DELETE_STATUS);
		when(client.listIssueStatuses()).thenReturn(statuses);
		when(client.listClosedIssueStatusIds()).thenReturn(CLOSED);
		when(client.listProjectIssues()).thenAnswer(invocation -> {
			Map<Long, Map<String, Object>> copy = new LinkedHashMap<>();
			redmine.forEach((id, issue) -> copy.put(id, new HashMap<>(issue)));
			return copy;
		});
		RedmineStubs.stubIssueTree(client, () -> redmine);
		when(client.createIssue(anyMap())).thenAnswer(invocation -> {
			Map<String, Object> payload = invocation.getArgument(0);
			Long parent = payload.get("parent_issue_id") instanceof Number number ? number.longValue() : null;
			long status = payload.get("status_id") instanceof Number number ? number.longValue() : OPEN;
			rejectOpenUnderClosed(parent, status);
			long id = nextId.getAndIncrement();
			redmine.put(id, issue(id, (String) payload.get("subject"), parent, status));
			writes.add("POST " + payload.get("subject"));
			return id;
		});
		Mockito.doAnswer(invocation -> {
			Long id = invocation.getArgument(0);
			Map<String, Object> payload = invocation.getArgument(1);
			Map<String, Object> issue = redmine.get(id);
			long status = IssueComparator.nestedId(issue, "status");
			boolean reopening = false;
			if (payload.get("status_id") instanceof Number number && !ignoreStatusChange.contains(id)) {
				reopening = CLOSED.contains(status) && !CLOSED.contains(number.longValue());
				status = number.longValue();
			}
			Long parent = IssueComparator.nestedId(issue, "parent");
			if (payload.containsKey("parent_issue_id")) {
				parent = payload.get("parent_issue_id") instanceof Number number ? number.longValue() : null;
				rejectOpenUnderClosed(parent, status);
			}
			if (reopening) {
				for (Long a = parent; a != null; a = IssueComparator.nestedId(redmine.get(a), "parent")) {
					rejectOpenUnderClosed(a, status);
				}
			}
			if (CLOSED.contains(status) && !CLOSED.contains(status(id)) && redmine.values().stream()
					.anyMatch(child -> id.equals(IssueComparator.nestedId(child, "parent"))
							&& !CLOSED.contains(IssueComparator.nestedId(child, "status")))) {
				throw new IllegalStateException("422 未完了の子チケットがあるため完了できません");
			}
			issue.put("status", Map.of("id", status));
			issue.remove("parent");
			if (parent != null) {
				issue.put("parent", Map.of("id", parent));
			}
			writes.add("PUT " + id + " status=" + status);
			return null;
		}).when(client).updateIssue(anyLong(), anyMap());
		factory = Mockito.mock(RedmineClientFactory.class);
		when(factory.createClient(any())).thenReturn(client);
	}

	private void rejectOpenUnderClosed(Long parent, long status) {
		if (parent != null && !CLOSED.contains(status) && CLOSED.contains(status(parent))) {
			throw new IllegalStateException("422 完了したチケットに未完了の子チケットを追加することはできません");
		}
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

	private void put(long id, String subject, Long parentId, long statusId) {
		redmine.put(id, issue(id, subject, parentId, statusId));
	}

	private long status(long id) {
		return IssueComparator.nestedId(redmine.get(id), "status");
	}

	private Path csv(String name, String... lines) throws IOException {
		Path file = tempDir.resolve(name);
		Files.writeString(file, HEADER + "\n" + String.join("\n", lines) + "\n", StandardCharsets.UTF_8);
		return file;
	}

	private int run(boolean dryRun, Long rootIssueId, List<String> files, String... extra) throws IOException {
		List<String> lines = new ArrayList<>(List.of(
				"projects:",
				"  - name: t",
				"    default: true",
				"    redmine: { baseUrl: 'http://127.0.0.1:1', apiKey: k, projectId: p }",
				"    sync:",
				"      trackerMap: { タスク: 2 }",
				"      status: { enabled: true, mode: BY_DATES, statusMap: { 未着手: '1', 完了: '5' } }",
				"      columns:",
				"        hierarchy: [大分類, 中分類, タスク]"));
		lines.addAll(List.of(extra));
		Path config = tempDir.resolve("sync-config.yml");
		Files.writeString(config, String.join("\n", lines) + "\n", StandardCharsets.UTF_8);
		SyncRunner runner = new SyncRunner(new SyncConfigService(new SyncConfigProperties()), new SpreadsheetParser(),
				new DiffCalculator(), new SyncExecutor(), factory, new TicketIdWriter(), new DirectorySync());
		return runner.runFiles(config.toString(), null, files.stream().map(f -> tempDir.resolve(f).toString()).toList(),
				dryRun, tempDir.resolve("logs").toString(), false, false, null, null, null, rootIssueId);
	}

	private int run(String... extra) throws IOException {
		return run(false, null, List.of("a.csv"), extra);
	}

	private int dryRun(String... extra) throws IOException {
		return run(true, null, List.of("a.csv"), extra);
	}

	private List<String> rows(String name) throws IOException {
		List<String> lines = Files.readAllLines(tempDir.resolve(name));
		return lines.subList(1, lines.size());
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

	private long logCount(String part) throws IOException {
		return logText().lines().filter(line -> line.contains(part)).count();
	}

	@Test
	@DisplayName("無効（既定）なら再オープンせず、従来どおりその行がエラーになる")
	void disabled_rowError() throws IOException {
		put(1, "A", null, DONE);
		csv("a.csv", "1,タスク,A,,,完了", ",タスク,A,,t1,未着手");

		assertThat(run()).isEqualTo(1);

		assertThat(writes).isEmpty();
		assertThat(status(1)).isEqualTo(DONE);
		assertThat(rows("a.csv").get(1)).contains(",エラー,").contains("未完了の子チケットを追加することはできません");
		verify(client, never()).listClosedIssueStatusIds();
		assertThat(logText()).doesNotContain("Reopen");
	}

	@Test
	@DisplayName("完了済みの仮想親に新しい子を追加するとき、祖先を浅い階層から順に再オープンする（1回だけ）")
	void virtualParents_reopenedTopDown() throws IOException {
		put(1, "A", null, DONE);
		put(2, "B", 1L, DONE);
		csv("a.csv", ",タスク,A,B,t1,未着手", ",タスク,A,B,t2,未着手");

		assertThat(run(REOPEN, VIRTUAL)).isEqualTo(0);

		assertThat(writes).containsExactly("PUT 1 status=2", "PUT 2 status=2", "POST t1", "POST t2");
		assertThat(rows("a.csv")).allSatisfy(row -> assertThat(row).contains(",作成,"));
		assertThat(logText()).contains("reopened parent #1 「A」 (status_id=2。未完了の子チケット 行2")
				.contains("Reopen Parents: true").contains("Reopened Parents: 2");
	}

	@Test
	@DisplayName("「完了」の親の行を再オープンし、ステータスと「更新」を1回で書き戻す。再実行では書き込まない")
	void parentRow_statusWrittenBack_secondRunNoWrites() throws IOException {
		put(1, "A", null, DONE);
		put(2, "B", 1L, DONE);
		Path file = csv("a.csv", "1,タスク,A,,,完了", "2,タスク,A,B,,完了", ",タスク,A,B,t1,未着手");
		String original = Files.readString(file);

		assertThat(run(REOPEN)).isEqualTo(0);

		assertThat(writes).containsExactly("PUT 1 status=2", "PUT 2 status=2", "POST t1");
		assertThat(rows("a.csv").get(0)).startsWith("1,タスク,A,,,進行中,").endsWith(",更新,");
		assertThat(rows("a.csv").get(1)).startsWith("2,タスク,A,B,,進行中,").endsWith(",更新,");
		assertThat(rows("a.csv").get(2)).startsWith("100,タスク,A,B,t1,未着手,").endsWith(",作成,");
		assertThat(Files.readString(tempDir.resolve("a.csv.bak"))).isEqualTo(original);

		writes.clear();
		assertThat(run(REOPEN)).isEqualTo(0);
		assertThat(writes).isEmpty();
		assertThat(rows("a.csv")).allSatisfy(row -> assertThat(row).endsWith(",変更なし,"));
	}

	@Test
	@DisplayName("同じ実行で「完了」にした親の行も、後の未完了の子のために再オープンする")
	void parentClosedEarlierInSameRun() throws IOException {
		put(1, "A", null, OPEN);
		csv("a.csv", "1,タスク,A,,,完了", ",タスク,A,,t1,未着手");

		assertThat(run(REOPEN)).isEqualTo(0);

		assertThat(writes).containsExactly("PUT 1 status=5", "PUT 1 status=2", "POST t1");
		assertThat(rows("a.csv").get(0)).startsWith("1,タスク,A,,,進行中,").endsWith(",更新,");
	}

	@Test
	@DisplayName("ステータス列が空欄の親の行は Redmine の現在のステータスのまま（再実行で戻さない）")
	void blankStatusParent_keepsRedmineStatus() throws IOException {
		put(1, "A", null, DONE);
		csv("a.csv", "1,タスク,A,,,", ",タスク,A,,t1,未着手");

		assertThat(run(REOPEN)).isEqualTo(0);
		assertThat(writes).containsExactly("PUT 1 status=2", "POST t1");

		writes.clear();
		assertThat(run(REOPEN)).isEqualTo(0);
		assertThat(writes).isEmpty();
		assertThat(status(1)).isEqualTo(IN_PROGRESS);
	}

	@Test
	@DisplayName("追加する子が完了・行に変更がない場合は再オープンしない")
	void closedChildOrUnchanged_noReopen() throws IOException {
		put(1, "A", null, DONE);
		put(2, "t0", 1L, DONE);
		csv("a.csv", "1,タスク,A,,,完了", "2,タスク,A,,t0,完了", ",タスク,A,,t1,完了");

		assertThat(run(REOPEN)).isEqualTo(0);

		assertThat(writes).containsExactly("POST t1");
		assertThat(status(1)).isEqualTo(DONE);
		assertThat(rows("a.csv").get(0)).startsWith("1,タスク,A,,,完了,").endsWith(",変更なし,");

		// 完了した親の下にもとから未完了の子があっても、変更がなければ何もしない
		put(100, "t1", 1L, OPEN);
		csv("a.csv", "1,タスク,A,,,完了", "2,タスク,A,,t0,完了", "100,タスク,A,,t1,未着手");
		writes.clear();
		assertThat(run(REOPEN)).isEqualTo(0);
		assertThat(writes).isEmpty();
	}

	@Test
	@DisplayName("既存の子を完了した親の下へ移すとき・完了した親の下で未完了に戻すときも、先に親を再オープンする")
	void existingChild_movedOrReopened() throws IOException {
		put(1, "A", null, DONE);
		put(2, "B", null, DONE);
		put(3, "t1", null, OPEN);
		put(4, "t2", 2L, DONE);
		csv("a.csv", "1,タスク,A,,,完了", "2,タスク,B,,,完了", "3,タスク,A,,t1,未着手", "4,タスク,B,,t2,未着手");

		assertThat(run(REOPEN)).isEqualTo(0);

		assertThat(writes).containsExactly("PUT 1 status=2", "PUT 3 status=1", "PUT 2 status=2", "PUT 4 status=1");
		assertThat(IssueComparator.nestedId(redmine.get(3L), "parent")).isEqualTo(1L);
	}

	@Test
	@DisplayName("完了したルートチケットとその祖先も、上から順に再オープンする")
	void closedRootAndAncestor_reopened() throws IOException {
		put(49, "ルートの親", null, DONE);
		put(ROOT, "ルート", 49L, DONE);
		csv("a.csv", ",タスク,A,,,未着手");

		assertThat(run(false, ROOT, List.of("a.csv"), REOPEN)).isEqualTo(0);

		assertThat(writes).containsExactly("PUT 49 status=2", "PUT 50 status=2", "POST A");
	}

	@Test
	@DisplayName("親をたどれない（取得できない）場合・親子関係が循環している場合も止まらずに続ける")
	void missingAncestorAndCycle() throws IOException {
		put(49, "取得できない親", null, OPEN);
		put(ROOT, "ルート", 49L, DONE);
		Mockito.doThrow(new IllegalStateException("403")).when(client).getIssue(49L);
		csv("a.csv", ",タスク,A,,,未着手", ",タスク,B,,,未着手");
		assertThat(run(false, ROOT, List.of("a.csv"), REOPEN)).isEqualTo(0);
		assertThat(writes).containsExactly("PUT 50 status=2", "POST A", "POST B");

		Map<Long, Map<String, Object>> cyclic = Map.of(1L, issue(1, "A", 2L, OPEN), 2L, issue(2, "B", 1L, OPEN));
		try (FileLogger logger = new FileLogger(tempDir.resolve("logs2").toString())) {
			ParentReopener reopener = new ParentReopener(new ParentReopener.Settings(IN_PROGRESS, CLOSED, Set.of()),
					cyclic, client, false, logger);
			reopener.reopenAncestors(new DiffItem(5, null, "t", "A > t", 2, null, "CREATE", null, 2L, Map.of(), false),
					new SyncResult.PlannedIssue(-1, 5, false, 1L, OPEN, "t"));
			assertThat(reopener.reopenedIssueIds()).isEmpty();
		}
	}

	@Test
	@DisplayName("dry-run では再オープンの予定をログに出すだけ（複数ファイルで共通の親は1回だけ）")
	void dryRun_logsOnly() throws IOException {
		put(1, "A", null, DONE);
		put(2, "B", 1L, DONE);
		Path file = csv("a.csv", ",タスク,A,B,t1,未着手");
		csv("b.csv", ",タスク,A,B,t2,未着手");
		String before = Files.readString(file);

		assertThat(run(true, null, List.of("a.csv", "b.csv"), REOPEN, VIRTUAL)).isEqualTo(0);

		verify(client, never()).createIssue(anyMap());
		verify(client, never()).updateIssue(anyLong(), anyMap());
		assertThat(Files.readString(file)).isEqualTo(before);
		assertThat(logCount("DRY_RUN REOPEN #1 「A」")).isEqualTo(1);
		assertThat(logCount("DRY_RUN REOPEN #2 「B」")).isEqualTo(1);
		assertThat(logText()).contains("Reopened Parents: 2（予定）");
	}

	@Test
	@DisplayName("dry-run: 同じ実行で「完了」にする予定の親・作成予定の親も再オープンの対象にする")
	void dryRun_plannedParents() throws IOException {
		put(1, "A", null, OPEN);
		csv("a.csv", "1,タスク,A,,,完了", ",タスク,A,B,,完了", ",タスク,A,B,t1,未着手");

		assertThat(dryRun(REOPEN)).isEqualTo(0);

		assertThat(logCount("DRY_RUN REOPEN")).isEqualTo(2);
		assertThat(logText()).containsSubsequence("DRY_RUN REOPEN #1 「A」", "「B」", "DRY_RUN CREATE 行4");
	}

	@Test
	@DisplayName("再オープンに失敗した親の子は同じ理由でエラー（APIは1回だけ）、孫は未実行、ほかの行は続ける")
	void reopenFailure_rowErrors_othersContinue() throws IOException {
		put(1, "A", null, DONE);
		put(2, "C", null, OPEN);
		csv("a.csv", "1,タスク,A,,,完了", ",タスク,A,B1,,未着手", ",タスク,A,B1,t1,未着手", ",タスク,A,B2,,未着手",
				"2,タスク,C,,,未着手", ",タスク,C,,t2,未着手");
		Mockito.doThrow(new IllegalStateException("422 だめ")).when(client).updateIssue(Mockito.eq(1L), anyMap());

		assertThat(run(REOPEN)).isEqualTo(1);

		verify(client, Mockito.times(1)).updateIssue(Mockito.eq(1L), anyMap());
		assertThat(writes).containsExactly("POST t2");
		List<String> rows = rows("a.csv");
		String reason = "親チケット#1 「A」 を再オープンできませんでした: 422 だめ";
		assertThat(rows.get(0)).startsWith("1,タスク,A,,,完了,").endsWith(",変更なし,");
		assertThat(rows.get(1)).contains(",エラー,").contains(reason);
		assertThat(rows.get(2)).contains(",未実行,");
		assertThat(rows.get(3)).contains(",エラー,").contains(reason);
		assertThat(rows.get(5)).endsWith(",作成,");
	}

	@Test
	@DisplayName("ワークフローで許可されず無視された（2xx だが完了のまま）場合もエラーにする。確認できない場合は続ける")
	void ignoredTransition_rowError() throws IOException {
		put(1, "A", null, DONE);
		put(2, "C", null, DONE);
		ignoreStatusChange.add(1L);
		Mockito.doThrow(new IllegalStateException("timeout")).when(client).getIssue(2L);
		csv("a.csv", "1,タスク,A,,,完了", ",タスク,A,,t1,未着手", "2,タスク,C,,,完了", ",タスク,C,,t2,未着手");

		assertThat(run(REOPEN)).isEqualTo(1);

		assertThat(rows("a.csv").get(1)).contains(",エラー,").contains("ワークフローで許可されているか確認");
		assertThat(rows("a.csv").get(0)).startsWith("1,タスク,A,,,完了,");
		assertThat(rows("a.csv").get(3)).endsWith(",作成,");
		assertThat(status(2)).isEqualTo(IN_PROGRESS);
	}

	@Test
	@DisplayName("status が Redmine にない・終了ステータス・一覧を取得できない場合は、書き込む前に検証エラー")
	void invalidStatus_nothingWritten() throws IOException {
		put(1, "A", null, DONE);
		csv("a.csv", "1,タスク,A,,,完了", ",タスク,A,,t1,未着手");

		assertThat(run("      reopenParents: { enabled: true, status: 存在しない }")).isEqualTo(1);
		assertThat(logText()).contains("sync.reopenParents.status「存在しない」が Redmine のステータスにありません");
		assertThat(run("      reopenParents: { enabled: true, status: 完了 }")).isEqualTo(1);
		assertThat(logText()).contains("sync.reopenParents.status「完了」（status_id=5）は終了したチケット扱い");
		when(client.listClosedIssueStatusIds()).thenReturn(Set.of());
		assertThat(run(REOPEN)).isEqualTo(1);
		assertThat(logText()).contains("終了したチケット扱いのステータスがないため");
		when(client.listClosedIssueStatusIds()).thenThrow(new IllegalStateException("403"));
		assertThat(run(REOPEN)).isEqualTo(1);
		assertThat(logText()).contains("sync.reopenParents: ステータスの一覧を取得できない");

		assertThat(writes).isEmpty();
		assertThat(rows("a.csv")).allSatisfy(row -> assertThat(row).contains(",未実行,"));
	}

	@Test
	@DisplayName("再オープンするステータス: 設定（名前・ID・statusMap）→「進行中」→ 最初の未完了ステータス")
	void resolveReopen() {
		Map<String, Long> statuses = new LinkedHashMap<>();
		statuses.put("受付", 1L);
		statuses.put("進行中", 2L);
		statuses.put("終了", 5L);
		StatusConfig map = new StatusConfig();
		map.setStatusMap(Map.of("作業中", "1"));
		ReopenParentsConfig config = new ReopenParentsConfig();

		assertThat(ParentAutoCloser.resolveReopen(config, null, statuses, CLOSED))
				.isEqualTo(new ParentAutoCloser.TargetStatus(2L, "進行中"));
		config.setStatus("1");
		assertThat(ParentAutoCloser.resolveReopen(config, map, statuses, CLOSED))
				.isEqualTo(new ParentAutoCloser.TargetStatus(1L, "作業中"));
		config.setStatus("受付");
		assertThat(ParentAutoCloser.resolveReopen(config, map, statuses, CLOSED))
				.isEqualTo(new ParentAutoCloser.TargetStatus(1L, "受付"));
		config.setStatus("12345");
		assertThatThrownBy(() -> ParentAutoCloser.resolveReopen(config, map, statuses, CLOSED))
				.isInstanceOf(IllegalArgumentException.class);
		config.setStatus(null);
		statuses.remove("進行中");
		assertThat(ParentAutoCloser.resolveReopen(config, null, statuses, CLOSED))
				.isEqualTo(new ParentAutoCloser.TargetStatus(1L, "受付"));
		assertThat(ParentAutoCloser.resolveReopen(config, null, Map.of("終了", 5L), CLOSED)).isNull();
	}

	@Test
	@DisplayName("自動完了と併用: 再オープンした親は未完了の子があれば進行中のまま書き戻し、子が完了したら再び完了にする")
	void withAutoClose() throws IOException {
		put(1, "A", null, DONE);
		put(2, "t0", 1L, DONE);
		Path file = csv("a.csv", "1,タスク,A,,,完了", "2,タスク,A,,t0,完了", ",タスク,A,,t1,未着手");
		String original = Files.readString(file);

		assertThat(run(REOPEN, AUTO_CLOSE)).isEqualTo(0);
		assertThat(writes).containsExactly("PUT 1 status=2", "POST t1");
		assertThat(rows("a.csv").get(0)).startsWith("1,タスク,A,,,進行中,").endsWith(",更新,");
		assertThat(rows("a.csv").get(2)).startsWith("100,");
		assertThat(Files.readString(tempDir.resolve("a.csv.bak"))).isEqualTo(original);

		Files.writeString(file, Files.readString(file).replace("t1,未着手", "t1,完了"));
		writes.clear();
		assertThat(run(REOPEN, AUTO_CLOSE)).isEqualTo(0);
		assertThat(writes).containsExactly("PUT 100 status=5", "PUT 1 status=5");
		assertThat(rows("a.csv").get(0)).startsWith("1,タスク,A,,,完了,");
	}

	@Test
	@DisplayName("自動完了と併用: 子の追加に失敗して子がすべて完了のままなら、親を再び完了にして「完了」を書き戻す")
	void withAutoClose_childFails_closedAgain() throws IOException {
		put(1, "A", null, DONE);
		put(2, "t0", 1L, DONE);
		csv("a.csv", "1,タスク,A,,,完了", "2,タスク,A,,t0,完了", ",タスク,A,,t1,未着手");
		Mockito.doThrow(new IllegalStateException("422 必須項目")).when(client).createIssue(anyMap());

		assertThat(run(REOPEN, AUTO_CLOSE)).isEqualTo(1);

		assertThat(writes).containsExactly("PUT 1 status=2", "PUT 1 status=5");
		assertThat(rows("a.csv").get(0)).startsWith("1,タスク,A,,,完了,").endsWith(",更新,");
	}

	@Test
	@DisplayName("自動完了と併用した dry-run: 再オープンする予定の親を未完了として判定する")
	void withAutoClose_dryRun() throws IOException {
		put(1, "A", null, OPEN);
		put(2, "B", 1L, DONE);
		csv("a.csv", "1,タスク,A,,,未着手", "2,タスク,A,B,,完了", ",タスク,A,B,t1,未着手");

		assertThat(dryRun(REOPEN, AUTO_CLOSE)).isEqualTo(0);

		// B が完了のままと判定されると、A は「子がすべて完了」になってしまう
		assertThat(logText()).contains("DRY_RUN REOPEN #2 「B」").doesNotContain("DRY_RUN AUTO_CLOSE")
				.contains("DRY_RUN AUTO_IN_PROGRESS #1 「A」");
		verify(client, never()).updateIssue(anyLong(), anyMap());
	}

	@Test
	@DisplayName("複数ファイル: 後のファイルで再オープンした親が前のファイルの行なら、その行にもステータスを書き戻す")
	void multiFile_parentRowInEarlierFile() throws IOException {
		put(1, "A", null, DONE);
		csv("a.csv", "1,タスク,A,,,完了");
		csv("b.csv", ",タスク,A,,t1,未着手");

		assertThat(run(false, null, List.of("a.csv", "b.csv"), REOPEN, VIRTUAL)).isEqualTo(0);

		assertThat(writes).containsExactly("PUT 1 status=2", "POST t1");
		assertThat(rows("a.csv").get(0)).startsWith("1,タスク,A,,,進行中,").endsWith(",更新,");
		assertThat(rows("b.csv").get(0)).startsWith("100,").endsWith(",作成,");
	}
}
