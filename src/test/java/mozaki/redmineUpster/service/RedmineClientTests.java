package mozaki.redmineUpster.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.is;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import mozaki.redmineUpster.cli.FileLogger;

class RedmineClientTests {

	private static String page(int from, int count, int total) {
		StringBuilder sb = new StringBuilder("{\"issues\":[");
		for (int i = 0; i < count; i++) {
			if (i > 0) {
				sb.append(',');
			}
			int id = from + i;
			sb.append("{\"id\":").append(id).append(",\"subject\":\"S").append(id)
					.append("\",\"status\":{\"id\":1}}");
		}
		sb.append("],\"total_count\":").append(total).append(",\"offset\":0,\"limit\":100}");
		return sb.toString();
	}

	@Test
	@DisplayName("プロジェクトのチケットをtotal_countまでページングして全件取得する（クローズ済みを含み、サブプロジェクトは除く）")
	void listProjectIssues_paginates() {
		RestTemplate restTemplate = new RestTemplate();
		MockRestServiceServer server = MockRestServiceServer.bindTo(restTemplate).build();
		String base = "http://redmine.local/issues.json?project_id=proj&subproject_id=!*&status_id=*&limit=100";
		server.expect(requestTo(base + "&offset=0")).andExpect(method(HttpMethod.GET))
				.andExpect(header("X-Redmine-API-Key", "key"))
				.andRespond(withSuccess(page(1, 100, 205), MediaType.APPLICATION_JSON));
		server.expect(requestTo(base + "&offset=100"))
				.andRespond(withSuccess(page(101, 100, 205), MediaType.APPLICATION_JSON));
		server.expect(requestTo(base + "&offset=200"))
				.andRespond(withSuccess(page(201, 5, 205), MediaType.APPLICATION_JSON));

		RedmineClient client = new RedmineClient("http://redmine.local/", "key", "proj", restTemplate);
		Map<Long, Map<String, Object>> issues = client.listProjectIssues();

		server.verify();
		assertThat(issues).hasSize(205);
		assertThat(issues.keySet()).startsWith(1L, 2L).endsWith(205L);
		assertThat(issues.get(150L)).containsEntry("subject", "S150");
	}

	@Test
	@DisplayName("チケットが無いプロジェクトは空で返す")
	void listProjectIssues_empty() {
		RestTemplate restTemplate = new RestTemplate();
		MockRestServiceServer server = MockRestServiceServer.bindTo(restTemplate).build();
		server.expect(requestTo(
				"http://redmine.local/issues.json?project_id=proj&subproject_id=!*&status_id=*&limit=100&offset=0"))
				.andRespond(withSuccess("{\"issues\":[],\"total_count\":0}", MediaType.APPLICATION_JSON));

		RedmineClient client = new RedmineClient("http://redmine.local", null, "proj", restTemplate);
		assertThat(client.listProjectIssues()).isEmpty();
		server.verify();
	}

	@Test
	@DisplayName("ユーザーは状態（有効・登録・ロック）ごとに取得して status を補う")
	void listUsers_byStatus() {
		RestTemplate restTemplate = new RestTemplate();
		MockRestServiceServer server = MockRestServiceServer.bindTo(restTemplate).build();
		server.expect(requestTo("http://redmine.local/users.json?status=1&limit=100&offset=0"))
				.andRespond(withSuccess("{\"users\":[{\"id\":5,\"login\":\"tanaka\"}],\"total_count\":1}",
						MediaType.APPLICATION_JSON));
		server.expect(requestTo("http://redmine.local/users.json?status=2&limit=100&offset=0"))
				.andRespond(withSuccess("{\"users\":[],\"total_count\":0}", MediaType.APPLICATION_JSON));
		server.expect(requestTo("http://redmine.local/users.json?status=3&limit=100&offset=0"))
				.andRespond(withSuccess("{\"users\":[{\"id\":6,\"login\":\"old\"}],\"total_count\":1}",
						MediaType.APPLICATION_JSON));

		RedmineClient client = new RedmineClient("http://redmine.local", "key", "proj", restTemplate);
		Map<Long, Map<String, Object>> users = client.listUsers();

		server.verify();
		assertThat(users.get(5L)).containsEntry("status", 1);
		assertThat(users.get(6L)).containsEntry("status", 3);
	}

	@Test
	@DisplayName("グループはメンバー込みで取得し、ユーザー作成は POST /users.json の id を返す")
	void listGroupsAndCreateUser() {
		RestTemplate restTemplate = new RestTemplate();
		MockRestServiceServer server = MockRestServiceServer.bindTo(restTemplate).build();
		server.expect(requestTo("http://redmine.local/groups.json?limit=100&offset=0"))
				.andRespond(withSuccess("{\"groups\":[{\"id\":20,\"name\":\"開発\"}]}", MediaType.APPLICATION_JSON));
		server.expect(requestTo("http://redmine.local/groups/20.json?include=users"))
				.andRespond(withSuccess("{\"group\":{\"id\":20,\"name\":\"開発\",\"users\":[{\"id\":5,\"name\":\"田中\"}]}}",
						MediaType.APPLICATION_JSON));
		server.expect(requestTo("http://redmine.local/users.json")).andExpect(method(HttpMethod.POST))
				.andRespond(withSuccess("{\"user\":{\"id\":10,\"login\":\"sato\"}}", MediaType.APPLICATION_JSON));

		RedmineClient client = new RedmineClient("http://redmine.local", "key", "proj", restTemplate);
		Map<Long, Map<String, Object>> groups = client.listGroups();
		assertThat(groups.get(20L).get("users")).asList().hasSize(1);
		assertThat(client.createUser(Map.of("login", "sato", "password", "secret"))).isEqualTo(10L);
		server.verify();
	}

	@Test
	@DisplayName("参照用: トラッカー・ステータス・カスタムフィールドの詳細を取得する（選択肢・トラッカーを含む）")
	void listReferenceDetails() {
		RestTemplate restTemplate = new RestTemplate();
		MockRestServiceServer server = MockRestServiceServer.bindTo(restTemplate).build();
		server.expect(requestTo("http://redmine.local/trackers.json")).andExpect(method(HttpMethod.GET))
				.andRespond(withSuccess("{\"trackers\":[{\"id\":2,\"name\":\"タスク\",\"default_status\":{\"id\":1,"
						+ "\"name\":\"新規\"},\"enabled_standard_fields\":[\"start_date\"]}]}", MediaType.APPLICATION_JSON));
		server.expect(requestTo("http://redmine.local/issue_statuses.json"))
				.andRespond(withSuccess("{\"issue_statuses\":[{\"id\":5,\"name\":\"完了\",\"is_closed\":true}]}",
						MediaType.APPLICATION_JSON));
		server.expect(requestTo("http://redmine.local/custom_fields.json"))
				.andExpect(header("X-Redmine-API-Key", "key"))
				.andRespond(withSuccess("{\"custom_fields\":[{\"id\":12,\"name\":\"工程\",\"customized_type\":\"issue\","
						+ "\"field_format\":\"list\",\"possible_values\":[{\"value\":\"設計\"}],"
						+ "\"trackers\":[{\"id\":2,\"name\":\"タスク\"}]}]}", MediaType.APPLICATION_JSON));

		RedmineClient client = new RedmineClient("http://redmine.local/", "key", "proj", restTemplate);
		assertThat(client.listTrackerDetails()).singleElement()
				.satisfies(t -> assertThat(t).containsEntry("name", "タスク")
						.containsEntry("enabled_standard_fields", java.util.List.of("start_date")));
		assertThat(client.listIssueStatusDetails()).singleElement()
				.satisfies(st -> assertThat(st).containsEntry("is_closed", true));
		assertThat(client.listCustomFields()).singleElement()
				.satisfies(cf -> assertThat(cf).containsEntry("field_format", "list")
						.containsEntry("possible_values", java.util.List.of(Map.of("value", "設計"))));
		server.verify();
	}

	@Test
	@DisplayName("ユーザー: 個人設定（pref）と send_information は \"user\" の外（トップレベル）で送る")
	void updateAndCreateUserWithExtras() {
		RestTemplate restTemplate = new RestTemplate();
		MockRestServiceServer server = MockRestServiceServer.bindTo(restTemplate).build();
		server.expect(requestTo("http://redmine.local/users/5.json")).andExpect(method(HttpMethod.PUT))
				.andExpect(jsonPath("$.user.mail_notification", is("none")))
				.andExpect(jsonPath("$.pref.hide_mail", is(false)))
				.andExpect(jsonPath("$.pref.time_zone", is("Tokyo")))
				.andExpect(jsonPath("$.pref.auto_watch_on", contains("issue_created")))
				.andRespond(withSuccess());
		server.expect(requestTo("http://redmine.local/users.json")).andExpect(method(HttpMethod.POST))
				.andExpect(jsonPath("$.user.login", is("sato")))
				.andExpect(jsonPath("$.send_information", is(true)))
				.andExpect(jsonPath("$.pref.time_zone", is("Tokyo")))
				.andRespond(withSuccess("{\"user\":{\"id\":10,\"login\":\"sato\"}}", MediaType.APPLICATION_JSON));
		server.expect(requestTo("http://redmine.local/projects.json?limit=100&offset=0"))
				.andRespond(withSuccess("{\"projects\":[{\"id\":3,\"identifier\":\"web\",\"name\":\"Web\"}],"
						+ "\"total_count\":1}", MediaType.APPLICATION_JSON));

		RedmineClient client = new RedmineClient("http://redmine.local", "key", "proj", restTemplate);
		client.updateUser(5L, Map.of("mail_notification", "none"), Map.of("pref",
				Map.of("hide_mail", false, "time_zone", "Tokyo", "auto_watch_on", java.util.List.of("issue_created"))));
		assertThat(client.createUser(Map.of("login", "sato"), Map.of("send_information", true, "pref",
				Map.of("time_zone", "Tokyo")))).isEqualTo(10L);
		assertThat(client.listProjects()).containsKey(3L);
		server.verify();
	}

	@Test
	@DisplayName("API キーのユーザーのIDを /users/current.json から取得する（応答にIDがなければ例外）")
	void getCurrentUserId() {
		RestTemplate restTemplate = new RestTemplate();
		MockRestServiceServer server = MockRestServiceServer.bindTo(restTemplate).build();
		server.expect(requestTo("http://redmine.local/users/current.json")).andExpect(method(HttpMethod.GET))
				.andExpect(header("X-Redmine-API-Key", "key"))
				.andRespond(withSuccess("{\"user\":{\"id\":3,\"login\":\"tool\"}}", MediaType.APPLICATION_JSON));
		server.expect(requestTo("http://redmine.local/users/current.json"))
				.andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

		RedmineClient client = new RedmineClient("http://redmine.local", "key", "proj", restTemplate);
		assertThat(client.getCurrentUserId()).isEqualTo(3L);
		org.assertj.core.api.Assertions.assertThatThrownBy(client::getCurrentUserId)
				.isInstanceOf(IllegalStateException.class);
		server.verify();
	}
	private static String issuesJson(long[][] idAndParent, int total) {
		StringBuilder sb = new StringBuilder("{\"issues\":[");
		for (int i = 0; i < idAndParent.length; i++) {
			if (i > 0) {
				sb.append(',');
			}
			sb.append("{\"id\":").append(idAndParent[i][0]).append(",\"subject\":\"S").append(idAndParent[i][0])
					.append('"');
			if (idAndParent[i][1] > 0) {
				sb.append(",\"parent\":{\"id\":").append(idAndParent[i][1]).append('}');
			}
			sb.append('}');
		}
		sb.append("],\"total_count\":").append(total).append('}');
		return sb.toString();
	}

	@Test
	@DisplayName("ルートの配下は parent_id=~ID で取得する（クローズ済みを含み、サブプロジェクトは除く）")
	void listIssueDescendants_usesParentFilter() {
		RestTemplate restTemplate = new RestTemplate();
		MockRestServiceServer server = MockRestServiceServer.bindTo(restTemplate).build();
		server.expect(requestTo("http://redmine.local/issues.json?project_id=proj&subproject_id=!*&status_id=*"
				+ "&parent_id=~10&limit=100&offset=0"))
				.andExpect(method(HttpMethod.GET))
				.andRespond(withSuccess(issuesJson(new long[][] { { 11, 10 }, { 12, 11 }, { 13, 12 } }, 3),
						MediaType.APPLICATION_JSON));

		RedmineClient client = new RedmineClient("http://redmine.local", "key", "proj", restTemplate);
		Map<Long, Map<String, Object>> issues = client.listIssueDescendants(10L);

		server.verify();
		assertThat(issues.keySet()).containsExactly(11L, 12L, 13L);
	}

	@Test
	@DisplayName("parent_id のフィルタが効かず子孫以外も返った場合は、警告して子孫だけに絞り込む")
	void listIssueDescendants_filterIgnored_filtersLocally(@TempDir Path logDir) throws Exception {
		RestTemplate restTemplate = new RestTemplate();
		MockRestServiceServer server = MockRestServiceServer.bindTo(restTemplate).build();
		// プロジェクト全体が返る（#10 自身・ルートの外の #1, #2・循環 #30/#31 を含む）
		server.expect(requestTo("http://redmine.local/issues.json?project_id=proj&subproject_id=!*&status_id=*"
				+ "&parent_id=~10&limit=100&offset=0"))
				.andRespond(withSuccess(issuesJson(new long[][] { { 1, 0 }, { 10, 1 }, { 11, 10 }, { 2, 1 },
						{ 12, 11 }, { 30, 31 }, { 31, 30 } }, 7), MediaType.APPLICATION_JSON));

		RedmineClient client = new RedmineClient("http://redmine.local", "key", "proj", restTemplate);
		FileLogger logger = new FileLogger(logDir.toString());
		client.setLogger(logger);
		Map<Long, Map<String, Object>> issues = client.listIssueDescendants(10L);
		logger.close();

		server.verify();
		assertThat(issues.keySet()).containsExactly(11L, 12L);
		assertThat(Files.readString(logger.getLogFile())).contains("[WARN]")
				.contains("#10 の子孫でないチケットが 5件含まれていました");
	}

	@Test
	@DisplayName("更新日時以降のチケットは updated_on=>=（秒単位・UTC）で取得する（ルートがあれば parent_id=~ も付ける）")
	void listIssuesUpdatedSince_usesUpdatedOnFilter() {
		RestTemplate restTemplate = new RestTemplate();
		MockRestServiceServer server = MockRestServiceServer.bindTo(restTemplate).build();
		server.expect(requestTo("http://redmine.local/issues.json?project_id=proj&subproject_id=!*&status_id=*"
				+ "&parent_id=~10&updated_on=%3E%3D2026-12-25T01:02:03Z&limit=100&offset=0"))
				.andRespond(withSuccess(issuesJson(new long[][] { { 12, 11 } }, 1), MediaType.APPLICATION_JSON));
		server.expect(requestTo("http://redmine.local/issues.json?project_id=proj&subproject_id=!*&status_id=*"
				+ "&updated_on=%3E%3D2026-12-25T01:02:03Z&limit=100&offset=0"))
				.andRespond(withSuccess(issuesJson(new long[][] {}, 0), MediaType.APPLICATION_JSON));

		RedmineClient client = new RedmineClient("http://redmine.local", "key", "proj", restTemplate);
		Instant since = Instant.parse("2026-12-25T01:02:03.456Z");
		// 親 #11 が変更分になくても絞り込まない
		assertThat(client.listIssuesUpdatedSince(10L, since).keySet()).containsExactly(12L);
		assertThat(client.listIssuesUpdatedSince(null, since)).isEmpty();
		server.verify();
	}

	@Test
	@DisplayName("件数は limit=1 の total_count で取得する（なければ -1）")
	void countIssues_usesTotalCount() {
		RestTemplate restTemplate = new RestTemplate();
		MockRestServiceServer server = MockRestServiceServer.bindTo(restTemplate).build();
		server.expect(requestTo("http://redmine.local/issues.json?project_id=proj&subproject_id=!*&status_id=*"
				+ "&parent_id=~10&limit=1&offset=0"))
				.andRespond(withSuccess(issuesJson(new long[][] { { 11, 10 } }, 9000), MediaType.APPLICATION_JSON));
		server.expect(requestTo("http://redmine.local/issues.json?project_id=proj&subproject_id=!*&status_id=*"
				+ "&limit=1&offset=0"))
				.andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

		RedmineClient client = new RedmineClient("http://redmine.local", "key", "proj", restTemplate);
		assertThat(client.countIssues(10L)).isEqualTo(9000);
		assertThat(client.countIssues(null)).isEqualTo(-1);
		server.verify();
	}
}
