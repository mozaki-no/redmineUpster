package mozaki.redmineUpster.cli;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import mozaki.redmineUpster.config.SyncConfigProperties;
import mozaki.redmineUpster.service.RedmineClient;
import mozaki.redmineUpster.service.RedmineClientFactory;
import mozaki.redmineUpster.service.SpreadsheetParser;
import mozaki.redmineUpster.service.SyncConfigService;
import mozaki.redmineUpster.service.TicketIdWriter;

/**
 * 複数ファイルの同期で、同じ範囲のチケット一覧を実行中に再利用すること（{@link IssueSnapshotCache}）のテスト。
 * <p>
 * 疑似Redmineは、サーバーの時刻で作成日時・更新日時を付け、子の期日から親の期日を再計算します（親の更新日時も変わる）。
 * </p>
 */
class IssueSnapshotReuseTests {

	private static final long NEW = 1L;
	private static final long IN_PROGRESS = 2L;
	private static final long DONE = 5L;
	private static final long DELETE_STATUS = 99L;
	private static final long TASK = 2L;
	private static final long SUMMARY = 6L;
	private static final long ROOT = 50L;
	private static final long ROOT_B = 60L;
	private static final long PROJECT = 10L;

	private static final String HEADER = "仕様書行,チケットID,トラッカー,大分類,タスク,完了予定,ステータス";
	private static final String VIRTUAL = "      virtualParents: { enabled: true, tracker: サマリ }";
	private static final String AUTO_CLOSE = "      autoCloseParents: { enabled: true, inProgress: false }";
	private static final String REOPEN = "      reopenParents: { enabled: true }";

	@TempDir
	Path tempDir;

	private Map<Long, Map<String, Object>> redmine;
	/** 疑似Redmineの時刻（チケットの取得・書き込みのたびに進む） */
	private Instant clock;
	private AtomicLong nextId;
	private List<String> writes;
	/** 書き込まずに 422 を返す件名 */
	private Predicate<String> reject;
	/** 書き込んだ後にタイムアウトになる件名 */
	private Predicate<String> timeoutAfterApply;
	/** 書き込みの後に1回だけ行う、ほかの利用者の操作 */
	private Runnable external;
	private RedmineClient client;
	private RedmineClientFactory factory;

	@BeforeEach
	void setUp() {
		redmine = new LinkedHashMap<>();
		clock = Instant.parse("2026-01-01T00:00:00Z");
		nextId = new AtomicLong(100);
		writes = new ArrayList<>();
		reject = subject -> false;
		timeoutAfterApply = subject -> false;
		external = null;
		put(ROOT, "ルートA", SUMMARY, null);
		put(ROOT_B, "ルートB", SUMMARY, null);

		client = Mockito.mock(RedmineClient.class);
		when(client.getProjectId()).thenReturn("p");
		when(client.getProjectNumericId()).thenReturn(PROJECT);
		when(client.getBaseUrl()).thenReturn("http://redmine.local");
		Map<String, Long> statuses = new LinkedHashMap<>();
		statuses.put("新規", NEW);
		statuses.put("進行中", IN_PROGRESS);
		statuses.put("終了", DONE);
		statuses.put("却下", DELETE_STATUS);
		when(client.listIssueStatuses()).thenReturn(statuses);
		when(client.listClosedIssueStatusIds()).thenReturn(Set.of(DONE, DELETE_STATUS));
		when(client.listProjectIssues()).thenAnswer(invocation -> scope(null));
		RedmineStubs.stubIssueTree(client, () -> redmine);
		when(client.countIssues(any())).thenAnswer(invocation -> scope(invocation.getArgument(0)).size());
		when(client.listIssuesUpdatedSince(any(), any())).thenAnswer(invocation -> {
			Instant since = invocation.getArgument(1);
			Map<Long, Map<String, Object>> issues = scope(invocation.getArgument(0));
			issues.values().removeIf(issue -> Instant.parse((String) issue.get("updated_on")).isBefore(since));
			return issues;
		});
		when(client.createIssue(anyMap())).thenAnswer(invocation -> {
			Map<String, Object> payload = invocation.getArgument(0);
			String subject = (String) payload.get("subject");
			rejectIfNeeded(subject);
			long id = nextId.getAndIncrement();
			put(id, subject, ((Number) payload.get("tracker_id")).longValue(), null);
			apply(id, payload);
			writes.add("POST " + subject);
			afterWrite(subject);
			return id;
		});
		Mockito.doAnswer(invocation -> {
			Long id = invocation.getArgument(0);
			Map<String, Object> payload = invocation.getArgument(1);
			String subject = String.valueOf(payload.getOrDefault("subject", redmine.get(id).get("subject")));
			rejectIfNeeded(subject);
			apply(id, payload);
			writes.add("PUT " + id);
			afterWrite(subject);
			return null;
		}).when(client).updateIssue(anyLong(), anyMap());
		factory = Mockito.mock(RedmineClientFactory.class);
		when(factory.createClient(any())).thenReturn(client);
	}

	private void rejectIfNeeded(String subject) {
		if (reject.test(subject)) {
			throw new IllegalStateException("422 " + subject);
		}
	}

	private void afterWrite(String subject) {
		if (external != null) {
			Runnable action = external;
			external = null;
			action.run();
		}
		if (timeoutAfterApply.test(subject)) {
			throw new IllegalStateException("Read timed out");
		}
	}

	/** 範囲（null ならプロジェクト全体）のチケットのコピー */
	private Map<Long, Map<String, Object>> scope(Long root) {
		Map<Long, Map<String, Object>> copy = new LinkedHashMap<>();
		redmine.forEach((id, issue) -> copy.put(id, new HashMap<>(issue)));
		return root == null ? copy : RedmineClient.descendantsOf(copy, root);
	}

	private void put(long id, String subject, long tracker, Long parent) {
		Map<String, Object> issue = new HashMap<>();
		issue.put("id", id);
		issue.put("subject", subject);
		issue.put("tracker", Map.of("id", tracker));
		issue.put("status", Map.of("id", NEW));
		issue.put("project", Map.of("id", PROJECT, "name", "p"));
		if (parent != null) {
			issue.put("parent", Map.of("id", parent));
		}
		redmine.put(id, issue);
		issue.put("created_on", touch(id));
	}

	private String touch(long id) {
		clock = clock.plusSeconds(60);
		redmine.get(id).put("updated_on", clock.toString());
		return clock.toString();
	}

	private void apply(long id, Map<String, Object> payload) {
		Map<String, Object> issue = redmine.get(id);
		payload.forEach((key, value) -> {
			switch (key) {
				case "subject", "due_date", "description" -> issue.put(key, value);
				case "tracker_id" -> issue.put("tracker", Map.of("id", value));
				case "status_id" -> issue.put("status", Map.of("id", value));
				case "parent_issue_id" -> {
					issue.remove("parent");
					if (value instanceof Number) {
						issue.put("parent", Map.of("id", value));
					}
				}
				default -> {
				}
			}
		});
		touch(id);
		// 親の期日 = 子の期日の最大（Redmine の「親チケットの日付は子チケットから計算」）
		for (Long parent = parent(id); parent != null; parent = parent(parent)) {
			Long current = parent;
			String due = redmine.values().stream().filter(i -> current.equals(IssueComparator.nestedId(i, "parent")))
					.map(i -> (String) i.get("due_date")).filter(Objects::nonNull).max(String::compareTo).orElse(null);
			if (due != null && !due.equals(redmine.get(parent).get("due_date"))) {
				redmine.get(parent).put("due_date", due);
				touch(parent);
			}
		}
	}

	private Long parent(long id) {
		return IssueComparator.nestedId(redmine.get(id), "parent");
	}

	private long status(long id) {
		return IssueComparator.nestedId(redmine.get(id), "status");
	}

	private List<Long> idsOf(String subject) {
		return redmine.entrySet().stream().filter(e -> subject.equals(e.getValue().get("subject")))
				.map(Map.Entry::getKey).toList();
	}

	private String csv(String name, String... lines) throws IOException {
		Files.writeString(tempDir.resolve(name), HEADER + "\n" + String.join("\n", lines) + "\n",
				StandardCharsets.UTF_8);
		return name;
	}

	private int run(boolean dryRun, Long root, List<String> files, String... extra) throws IOException {
		List<String> lines = new ArrayList<>(List.of(
				"projects:",
				"  - name: t",
				"    default: true",
				"    redmine: { baseUrl: 'http://127.0.0.1:1', apiKey: k, projectId: p }",
				"    sync:",
				"      trackerMap: { タスク: 2, サマリ: 6 }",
				"      deletion: { statusId: 99 }",
				"      status: { enabled: true, mode: BY_DATES, statusMap: { 未着手: '1', 進行中: '2', 完了: '5' } }",
				"      columns:",
				"        hierarchy: [大分類, タスク]"));
		lines.addAll(List.of(extra));
		Path config = tempDir.resolve("sync-config.yml");
		Files.writeString(config, String.join("\n", lines) + "\n", StandardCharsets.UTF_8);
		SyncRunner runner = new SyncRunner(new SyncConfigService(new SyncConfigProperties()), new SpreadsheetParser(),
				new DiffCalculator(), new SyncExecutor(), factory, new TicketIdWriter(), new DirectorySync());
		return runner.runFiles(config.toString(), null, files.stream().map(f -> tempDir.resolve(f).toString()).toList(),
				dryRun, tempDir.resolve("logs").toString(), false, false, null, null, null, root);
	}

	/** データ行（見出しを除く） */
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

	/** 同じルートの 30ファイル（1行が既存のチケット、1行が新規） */
	private List<String> thirtyFiles() throws IOException {
		put(1, "既存", SUMMARY, ROOT);
		List<String> files = new ArrayList<>();
		for (int i = 0; i < 30; i++) {
			put(200 + i, "T" + i, TASK, 1L);
			files.add(csv("f" + i + ".csv", "10," + (200 + i) + ",タスク,既存,T" + i + ",,未着手",
					"11,,タスク,既存,N" + i + ",,未着手"));
		}
		return files;
	}

	@Test
	@DisplayName("同じルートの30ファイル: 一覧の全件取得はファイルの同期で1回だけ（終盤の論理削除の確認は別に1回）")
	void sameRoot_oneFullFetch() throws IOException {
		assertThat(run(false, ROOT, thirtyFiles(), VIRTUAL)).isEqualTo(0);

		verify(client, times(1 + 1)).listIssueDescendants(ROOT); // ファイルの同期 1回 ＋ 論理削除の前 1回
		verify(client, times(29)).listIssuesUpdatedSince(eq(ROOT), any());
		verify(client, never()).listProjectIssues();
		assertThat(logText()).contains("Issue list fetches: full=1 delta=29 (file sync), final=1");
		assertThat(writes).hasSize(30).allMatch(write -> write.startsWith("POST N"));
		assertThat(redmine.values()).noneMatch(issue -> Map.of("id", DELETE_STATUS).equals(issue.get("status")));
	}

	@Test
	@DisplayName("親チケットの自動完了が有効なら、終盤の取得はもう1回増えるだけ")
	void sameRoot_withAutoClose() throws IOException {
		assertThat(run(false, ROOT, thirtyFiles(), VIRTUAL, AUTO_CLOSE)).isEqualTo(0);

		verify(client, times(1 + 2)).listIssueDescendants(ROOT);
		assertThat(logText()).contains("Issue list fetches: full=1 delta=29 (file sync), final=2");
	}

	@Test
	@DisplayName("ルートがなくても、プロジェクト全体の一覧を再利用する。1ファイルだけなら件数・変更分は取得しない")
	void noRoot_andSingleFile() throws IOException {
		assertThat(run(false, ROOT, List.of(csv("c.csv", "1,,タスク,C,c1,,未着手")), VIRTUAL)).isEqualTo(0);
		verify(client, times(1 + 1)).listIssueDescendants(ROOT);
		verify(client, never()).listIssuesUpdatedSince(any(), any());
		verify(client, never()).countIssues(any());

		Mockito.clearInvocations(client);
		String a = csv("a.csv", "1,,タスク,A,a1,,未着手");
		String b = csv("b.csv", "1,,タスク,A,b1,,未着手");
		assertThat(run(false, null, List.of(a, b), VIRTUAL)).isEqualTo(0);
		verify(client, times(1 + 1)).listProjectIssues();
		verify(client, times(1)).listIssuesUpdatedSince(eq(null), any());
		assertThat(idsOf("A")).hasSize(1);
	}

	@Test
	@DisplayName("先のファイルで作成した仮想親を後のファイルが再利用し、二重に作成しない")
	void virtualParent_reused() throws IOException {
		List<String> files = List.of(csv("a.csv", "1,,タスク,A,a1,,未着手"), csv("b.csv", "1,,タスク,A,b1,,未着手"),
				csv("c.csv", "1,,タスク,A,c1,,未着手"));

		assertThat(run(false, ROOT, files, VIRTUAL)).isEqualTo(0);

		assertThat(writes).containsExactly("POST A", "POST a1", "POST b1", "POST c1");
		Long virtual = idsOf("A").get(0);
		assertThat(parent(virtual)).isEqualTo(ROOT);
		assertThat(List.of("a1", "b1", "c1")).allMatch(subject -> virtual.equals(parent(idsOf(subject).get(0))));
		verify(client, times(1 + 1)).listIssueDescendants(ROOT);
	}

	@Test
	@DisplayName("仮想親の作成に失敗したら後のファイルで作成し、応答だけ失敗して実際は作成済みなら再利用する")
	void virtualParent_createFailure() throws IOException {
		boolean[] failed = { false };
		reject = subject -> subject.equals("A") && !failed[0] && (failed[0] = true);
		boolean[] timedOut = { false };
		timeoutAfterApply = subject -> subject.equals("B") && !timedOut[0] && (timedOut[0] = true);
		List<String> files = List.of(csv("a.csv", "1,,タスク,A,a1,,未着手", "2,,タスク,B,b1,,未着手"),
				csv("b.csv", "1,,タスク,A,a2,,未着手", "2,,タスク,B,b2,,未着手"));

		assertThat(run(false, ROOT, files, VIRTUAL)).isEqualTo(1);

		assertThat(writes).containsExactly("POST B", "POST A", "POST a2", "POST b2");
		assertThat(idsOf("A")).hasSize(1);
		assertThat(idsOf("B")).hasSize(1);
		assertThat(rows("a.csv")).allMatch(row -> row.contains(",未実行,"));
		assertThat(rows("b.csv")).allMatch(row -> row.contains(",作成,"));
		assertThat(parent(idsOf("a2").get(0))).isEqualTo(idsOf("A").get(0));
	}

	@Test
	@DisplayName("更新に失敗した内容は後のファイルで更新済みとみなさず、応答だけ失敗して反映済みなら変更なしにする")
	void updateFailure_serverStateIsUsed() throws IOException {
		put(1, "旧1", TASK, ROOT);
		put(2, "旧2", TASK, ROOT);
		boolean[] failed = { false };
		reject = subject -> subject.equals("新1") && !failed[0] && (failed[0] = true);
		timeoutAfterApply = subject -> subject.equals("新2");
		List<String> files = List.of(csv("a.csv", "1,1,タスク,新1,,,未着手", "2,2,タスク,新2,,,未着手"),
				csv("b.csv", "1,1,タスク,新1,,,未着手", "2,2,タスク,新2,,,未着手"));

		assertThat(run(false, ROOT, files)).isEqualTo(1);

		assertThat(writes).containsExactly("PUT 2", "PUT 1");
		assertThat(rows("a.csv")).allMatch(row -> row.contains(",エラー,"));
		assertThat(rows("b.csv").get(0)).contains(",更新,");
		assertThat(rows("b.csv").get(1)).contains(",変更なし,");
	}

	@Test
	@DisplayName("ルートが交互に変わっても、ルートごとに1回だけ取得し、同じ名前の仮想親を混ぜない")
	void twoRoots_notMixed() throws IOException {
		csv("a1.csv", "1,,タスク,X,a1,,未着手");
		csv("b1.csv", "1,,タスク,X,b1,,未着手");
		csv("a2.csv", "1,,タスク,X,a2,,未着手");
		csv("b2.csv", "1,,タスク,X,b2,,未着手");

		assertThat(run(false, null, List.of(), VIRTUAL, "      files:", rootFile("a1.csv", ROOT),
				rootFile("b1.csv", ROOT_B), rootFile("a2.csv", ROOT), rootFile("b2.csv", ROOT_B))).isEqualTo(0);

		assertThat(idsOf("X")).hasSize(2);
		for (String[] pair : new String[][] { { "a1", "a2", "50" }, { "b1", "b2", "60" } }) {
			Long virtual = parent(idsOf(pair[0]).get(0));
			assertThat(parent(idsOf(pair[1]).get(0))).isEqualTo(virtual);
			assertThat(parent(virtual)).isEqualTo(Long.valueOf(pair[2]));
		}
		for (Long root : List.of(ROOT, ROOT_B)) {
			verify(client, times(1 + 1)).listIssueDescendants(root);
			verify(client, times(1)).listIssuesUpdatedSince(eq(root), any());
		}
	}

	@Test
	@DisplayName("別のルートの配下へ移したチケットは、元のルートの一覧から除き、移動先では子孫も含めて使う")
	void movedBetweenRoots() throws IOException {
		put(1, "V", SUMMARY, ROOT);
		put(2, "v1", TASK, 1L);
		put(3, "a", TASK, ROOT);
		put(4, "b", TASK, ROOT_B);
		clock = clock.plusSeconds(86400); // 子 #2 の更新日時は、変更分を取得する起点より古い
		put(5, "c", TASK, ROOT_B);
		csv("a1.csv", "1,3,タスク,a,,,未着手");
		csv("b1.csv", "1,4,タスク,b,,,未着手", "2,5,タスク,c,,,未着手", "3,1,サマリ,V,,,未着手");
		csv("a2.csv", "1,,タスク,V,a2,,未着手");
		csv("b2.csv", "1,2,タスク,V,v1,,未着手");

		assertThat(run(false, null, List.of(), VIRTUAL, "      files:", rootFile("a1.csv", ROOT),
				rootFile("b1.csv", ROOT_B), rootFile("a2.csv", ROOT), rootFile("b2.csv", ROOT_B))).isEqualTo(0);

		// ルートA では V を新しく作り、ルートB では移した #1 と子 #2 をそのまま使う
		assertThat(writes).containsExactly("PUT 1", "POST V", "POST a2");
		assertThat(parent(1)).isEqualTo(ROOT_B);
		assertThat(parent(parent(idsOf("a2").get(0)))).isEqualTo(ROOT);
		assertThat(rows("b2.csv").get(0)).contains(",変更なし,");
		assertThat(logText()).contains("全件を取得し直します");
	}

	private static String rootFile(String name, long root) {
		return "        - { path: " + name + ", rootIssueId: " + root + " }";
	}

	@Test
	@DisplayName("dry-run は Redmine にもファイルにも書き込まず、一覧は1回だけ取得する")
	void dryRun_noWrites() throws IOException {
		List<String> files = thirtyFiles();
		Map<String, String> before = new HashMap<>();
		for (String file : files) {
			before.put(file, Files.readString(tempDir.resolve(file)));
		}

		assertThat(run(true, ROOT, files, VIRTUAL, AUTO_CLOSE)).isEqualTo(0);

		assertThat(writes).isEmpty();
		for (String file : files) {
			assertThat(Files.readString(tempDir.resolve(file))).isEqualTo(before.get(file));
			assertThat(tempDir.resolve(file + ".bak")).doesNotExist();
		}
		verify(client, times(1)).listIssueDescendants(ROOT);
		verify(client, never()).listIssuesUpdatedSince(any(), any());
		verify(client, never()).countIssues(any());
	}

	@Test
	@DisplayName("書き戻しは各ファイルの行ごとに行い、仕様書行の列・行の順序・.bak を保つ")
	void writeBack_perFile() throws IOException {
		put(1, "A", SUMMARY, ROOT);
		put(2, "既存", TASK, 1L);
		List<String> files = List.of(
				csv("a.csv", "12,,タスク,A,a2,,未着手", "7,2,タスク,A,既存,,未着手", "30,,タスク,A,NG,,未着手"),
				csv("b.csv", "12,,タスク,A,b2,,未着手", "5,,タスク,A,b1,,未着手"));
		String original = Files.readString(tempDir.resolve("a.csv"));
		reject = "NG"::equals;

		assertThat(run(false, ROOT, files, VIRTUAL)).isEqualTo(1);

		assertThat(Files.readAllLines(tempDir.resolve("a.csv")).get(0))
				.isEqualTo(HEADER + ",最終同期日時,同期結果,エラー理由");
		assertThat(withoutTime("a.csv")).containsExactly("12," + idsOf("a2").get(0) + ",タスク,A,a2,,未着手,作成,",
				"7,2,タスク,A,既存,,未着手,変更なし,", "30,,タスク,A,NG,,未着手,エラー,422 NG");
		assertThat(withoutTime("b.csv")).containsExactly("12," + idsOf("b2").get(0) + ",タスク,A,b2,,未着手,作成,",
				"5," + idsOf("b1").get(0) + ",タスク,A,b1,,未着手,作成,");
		assertThat(Files.readString(tempDir.resolve("a.csv.bak"))).isEqualTo(original);
		assertThat(tempDir.resolve("b.csv.bak")).exists();
	}

	private List<String> withoutTime(String name) throws IOException {
		return rows(name).stream().map(row -> row.replaceAll("\\d{4}/\\d\\d/\\d\\d \\d\\d:\\d\\d:\\d\\d,", ""))
				.collect(Collectors.toList());
	}

	@Test
	@DisplayName("先のファイルで再オープンした親は、後のファイルでは未完了として扱う（再オープンは1回）")
	void reopenedParent_visibleToLaterFile() throws IOException {
		put(1, "A", SUMMARY, ROOT);
		redmine.get(1L).put("status", Map.of("id", DONE));
		List<String> files = List.of(csv("a.csv", "1,,タスク,A,a1,,未着手"), csv("b.csv", "1,,タスク,A,b1,,未着手"));

		assertThat(run(false, ROOT, files, VIRTUAL, REOPEN)).isEqualTo(0);

		assertThat(writes).containsExactly("PUT 1", "POST a1", "POST b1");
		assertThat(status(1)).isEqualTo(IN_PROGRESS);
		verify(client, times(1 + 1)).listIssueDescendants(ROOT);
	}

	@Test
	@DisplayName("子の更新で Redmine が再計算した親の値も、後のファイルの比較に使う")
	void recalculatedParent_visibleToLaterFile() throws IOException {
		put(1, "A", SUMMARY, ROOT);
		redmine.get(1L).put("due_date", "2026-01-10");
		put(2, "a1", TASK, 1L);
		redmine.get(2L).put("due_date", "2026-01-10");
		clock = clock.plusSeconds(86400);
		put(3, "x", TASK, ROOT);
		List<String> files = List.of(csv("a.csv", "1,2,タスク,A,a1,2026/01/20,未着手"),
				csv("b.csv", "1,1,サマリ,A,,2026/01/20,未着手"));

		assertThat(run(false, ROOT, files, VIRTUAL)).isEqualTo(0);

		assertThat(redmine.get(1L).get("due_date")).isEqualTo("2026-01-20");
		assertThat(rows("b.csv").get(0)).contains(",変更なし,");
	}

	@Test
	@DisplayName("ファイルの間にほかの利用者が変更・削除しても、後のファイルに反映する（削除は全件を取得し直す）")
	void externalChanges() throws IOException {
		put(1, "a", TASK, ROOT);
		put(2, "b", TASK, ROOT);
		put(3, "V", SUMMARY, ROOT);
		clock = clock.plusSeconds(86400);
		put(4, "x", TASK, ROOT);
		external = () -> {
			redmine.get(2L).put("subject", "他の人が変更");
			touch(2);
		};
		assertThat(run(false, ROOT, List.of(csv("a.csv", "1,1,タスク,a改,,,未着手"), csv("b.csv", "1,2,タスク,b,,,未着手")),
				VIRTUAL)).isEqualTo(0);
		assertThat(writes).startsWith("PUT 1", "PUT 2");
		assertThat(redmine.get(2L).get("subject")).isEqualTo("b");
		verify(client, times(1 + 1)).listIssueDescendants(ROOT);

		// 仮想親に使うはずだったチケット #3 が削除された
		Mockito.clearInvocations(client);
		redmine.get(3L).put("status", Map.of("id", NEW));
		clock = clock.plusSeconds(86400);
		touch(1);
		external = () -> redmine.remove(3L);
		assertThat(run(false, ROOT, List.of(csv("a.csv", "1,1,タスク,a,,,未着手"), csv("b.csv", "1,,タスク,V,v1,,未着手")),
				VIRTUAL)).isEqualTo(0);
		assertThat(idsOf("V")).hasSize(1).doesNotContain(3L);
		verify(client, times(2 + 1)).listIssueDescendants(ROOT);
		assertThat(logText()).contains("チケットの件数が合いません");
	}

	@Test
	@DisplayName("更新日時がない・変更分や件数を取得できない場合は、従来どおり全件を取得し直す")
	void fallsBackToFullFetch() throws IOException {
		List<String> files = List.of(csv("a.csv", "1,,タスク,A,a1,,未着手"), csv("b.csv", "1,,タスク,A,b1,,未着手"));
		Mockito.doThrow(new IllegalStateException("500")).when(client).listIssuesUpdatedSince(any(), any());
		assertThat(run(false, ROOT, files, VIRTUAL)).isEqualTo(0);
		assertThat(logText()).contains("変更のあったチケットを取得できません");
		assertThat(idsOf("A")).hasSize(1);
		verify(client, times(2 + 1)).listIssueDescendants(ROOT);

		Mockito.clearInvocations(client);
		Mockito.doReturn(-1).when(client).countIssues(any());
		files = List.of(csv("a.csv", "1,,タスク,B,a1,,未着手"), csv("b.csv", "1,,タスク,B,b1,,未着手"));
		assertThat(run(false, ROOT, files, VIRTUAL)).isEqualTo(0);
		assertThat(logText()).contains("件数を確認できません");
		assertThat(idsOf("B")).hasSize(1);
		verify(client, times(2 + 1)).listIssueDescendants(ROOT);

		Mockito.clearInvocations(client);
		Mockito.doAnswer(invocation -> scope(invocation.getArgument(0)).size()).when(client).countIssues(any());
		put(1, "x", TASK, ROOT);
		redmine.get(1L).remove("updated_on");
		files = List.of(csv("a.csv", "1,,タスク,C,a1,,未着手"), csv("b.csv", "1,,タスク,C,b1,,未着手"));
		assertThat(run(false, ROOT, files, VIRTUAL)).isEqualTo(0);
		assertThat(idsOf("C")).hasSize(1);
		verify(client, times(2 + 1)).listIssueDescendants(ROOT);
		assertThat(logText()).contains("更新日時がありません");
	}
}
