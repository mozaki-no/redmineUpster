package mozaki.redmineUpster.cli;

import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.when;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

import mozaki.redmineUpster.service.RedmineClient;

/**
 * 疑似Redmine（モックの RedmineClient）に、チケットの個別取得（getIssue）と
 * ルート配下の取得（listIssueDescendants。parent_id=~N 相当）を設定します。
 */
final class RedmineStubs {

	private RedmineStubs() {
	}

	/**
	 * @param client モックの RedmineClient
	 * @param redmine 疑似Redmineのチケット（チケットID → チケット情報。呼び出しのたびに読む）
	 */
	static void stubIssueTree(RedmineClient client, Supplier<Map<Long, Map<String, Object>>> redmine) {
		when(client.getIssue(anyLong())).thenAnswer(invocation -> {
			Map<String, Object> issue = redmine.get().get((Long) invocation.getArgument(0));
			return issue == null ? null : new HashMap<>(issue);
		});
		when(client.listIssueDescendants(anyLong())).thenAnswer(invocation -> {
			Map<Long, Map<String, Object>> copy = new LinkedHashMap<>();
			redmine.get().forEach((id, issue) -> copy.put(id, new HashMap<>(issue)));
			return RedmineClient.descendantsOf(copy, (Long) invocation.getArgument(0));
		});
	}
}
