package mozaki.redmineUpster.service;

import java.net.URI;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;

import mozaki.redmineUpster.cli.FileLogger;
import mozaki.redmineUpster.config.ProxyConfig;

/**
 * Redmine APIクライアント。
 * <p>
 * RedmineサーバーとのHTTP通信を行い、チケットの取得・作成・更新を実行します。
 * </p>
 */
public class RedmineClient {

	static {
		// JDK は HTTPS のトンネル（CONNECT）の Basic 認証可否を、JVM で最初に http/https の接続を開くときに1回だけ読む。
		// プロキシ設定のないプロジェクトやバックアップのダウンロードが先に接続しても、後のプロキシ認証が 407 にならないよう、
		// このクライアントで最初の接続を開くより前に必ず許可しておく。
		ProxyConfig.allowBasicProxyAuthentication();
	}

	private static final String ISSUES_ENDPOINT = "/issues.json";
	private static final String API_KEY_HEADER = "X-Redmine-API-Key";
	private static final String CONNECTION_HEADER = "Connection";
	private static final String CONNECTION_CLOSE = "close";
	private static final String RESPONSE_ISSUE_KEY = "issue";
	private static final String RESPONSE_ID_KEY = "id";
	/** チケット一覧取得の1ページ件数（Redmineの上限は既定で100） */
	static final int PAGE_SIZE = 100;
	/** ユーザーの状態（1=有効, 2=登録, 3=ロック） */
	private static final int[] USER_STATUSES = { 1, 2, 3 };

	private final String baseUrl;
	private final String apiKey;
	private final String projectId;
	private final RestTemplate restTemplate;
	private FileLogger logger;
	private Long projectNumericId;
	private ClientHttpRequestFactory downloadRequestFactory;
	private String connectionDescription = "直接接続";

	/**
	 * RedmineClientを構築します。
	 *
	 * @param baseUrl RedmineのベースURL
	 * @param apiKey APIキー
	 * @param projectId プロジェクトID
	 * @param restTemplate RestTemplate
	 */
	public RedmineClient(String baseUrl, String apiKey, String projectId, RestTemplate restTemplate) {
		this.baseUrl = normalizeBaseUrl(baseUrl);
		this.apiKey = apiKey;
		this.projectId = projectId;
		this.restTemplate = restTemplate;
	}

	/**
	 * チケットを作成します。
	 *
	 * @param issue チケット情報
	 * @return 作成されたチケットのID（失敗時はnull）
	 */
	@SuppressWarnings("rawtypes")
	public Long createIssue(Map<String, Object> issue) {
		String url = baseUrl + ISSUES_ENDPOINT;
		Map<String, Object> requestBody = Map.of(RESPONSE_ISSUE_KEY, issue);
		HttpEntity<Map<String, Object>> entity = buildEntity(requestBody);

		debugLog("Request URL: " + url);
		debugLog("Request body: " + formatBodyForLog(requestBody));

		ResponseEntity<Map> response = restTemplate.postForEntity(url, entity, Map.class);

		debugLog("Response status: " + response.getStatusCode());
		debugLog("Response body: " + response.getBody());

		Map body = response.getBody();
		if (body == null || !body.containsKey(RESPONSE_ISSUE_KEY)) {
			return null;
		}
		Map issueData = (Map) body.get(RESPONSE_ISSUE_KEY);
		Object id = issueData.get(RESPONSE_ID_KEY);
		if (id instanceof Number) {
			return ((Number) id).longValue();
		}
		return null;
	}

	/**
	 * チケットを更新します。
	 *
	 * @param issueId チケットID
	 * @param issue 更新情報
	 */
	public void updateIssue(Long issueId, Map<String, Object> issue) {
		String url = baseUrl + "/issues/" + issueId + ".json";
		Map<String, Object> requestBody = Map.of(RESPONSE_ISSUE_KEY, issue);
		HttpEntity<Map<String, Object>> entity = buildEntity(requestBody);

		debugLog("Request URL: " + url);
		debugLog("Request body: " + formatBodyForLog(requestBody));

		restTemplate.put(url, entity);

		debugLog("Response status: 200 OK (PUT success)");
	}

	/**
	 * チケットを取得します。
	 *
	 * @param issueId チケットID
	 * @return チケット情報（レスポンスの "issue" 部分）。存在しない場合（404）はnull
	 */
	@SuppressWarnings({ "rawtypes", "unchecked" })
	public Map<String, Object> getIssue(Long issueId) {
		String url = baseUrl + "/issues/" + issueId + ".json";
		debugLog("Request URL: GET " + url);
		try {
			ResponseEntity<Map> response = restTemplate.exchange(url, HttpMethod.GET, buildEntity(null), Map.class);
			Map body = response.getBody();
			if (body == null || !(body.get(RESPONSE_ISSUE_KEY) instanceof Map)) {
				return null;
			}
			return (Map<String, Object>) body.get(RESPONSE_ISSUE_KEY);
		} catch (HttpClientErrorException.NotFound ex) {
			debugLog("Response status: 404 NOT_FOUND");
			return null;
		}
	}

	/**
	 * 同期先プロジェクトのチケットを全件取得します（クローズ済みを含む、サブプロジェクトは含まない）。
	 * <p>
	 * {@code GET /issues.json?project_id=...&subproject_id=!*&status_id=*&limit=100&offset=...}
	 * を total_count に達するまでページングして取得します。
	 * </p>
	 *
	 * @return チケットID → チケット情報（取得順）
	 */
	public Map<Long, Map<String, Object>> listProjectIssues() {
		Map<Long, Map<String, Object>> issues = listIssues(Map.of());
		debugLog("Project issues fetched: " + issues.size());
		return issues;
	}

	/**
	 * 同期先プロジェクトのチケットのうち、指定したチケットの子孫（子・孫…）を全件取得します
	 * （クローズ済みを含む、サブプロジェクトは含まない。指定したチケット自身は含まない）。
	 * <p>
	 * {@code GET /issues.json?project_id=...&subproject_id=!*&status_id=*&parent_id=~<rootId>&limit=100&offset=...}
	 * をページングして取得します。古い Redmine などで parent_id のフィルタが効かず子孫以外のチケットが返った場合は、
	 * 警告して、返ったチケットの親子関係から子孫だけに絞り込みます（結果はサーバーのフィルタに依存しない）。
	 * </p>
	 *
	 * @param rootId 親（ルート）チケットのID
	 * @return チケットID → チケット情報（取得順）
	 */
	public Map<Long, Map<String, Object>> listIssueDescendants(long rootId) {
		Map<Long, Map<String, Object>> fetched = listIssues(Map.of("parent_id", "~" + rootId));
		Map<Long, Map<String, Object>> descendants = descendantsOf(fetched, rootId);
		if (descendants.size() != fetched.size()) {
			String message = "parent_id=~" + rootId + " の取得結果に #" + rootId + " の子孫でないチケットが "
					+ (fetched.size() - descendants.size()) + "件含まれていました（Redmine が parent_id のフィルタに"
					+ "対応していない可能性があります）。取得結果から子孫だけに絞り込みます";
			if (logger != null) {
				logger.warn(message);
			}
		}
		debugLog("Issues under #" + rootId + " fetched: " + descendants.size());
		return descendants;
	}

	/**
	 * 指定した日時以降に更新されたチケットを取得します（クローズ済みを含む、サブプロジェクトは含まない）。
	 * <p>
	 * {@link #listProjectIssues} / {@link #listIssueDescendants} の条件に {@code updated_on=>=<日時>} を加えて
	 * ページングで取得します。親子関係での絞り込みはしません（変更分だけでは親をたどれないため、呼び出し側で行う）。
	 * </p>
	 *
	 * @param rootId 親（ルート）チケットのID（null ならプロジェクト全体）
	 * @param since この日時以降（秒単位・UTC）
	 * @return チケットID → チケット情報（取得順）
	 */
	public Map<Long, Map<String, Object>> listIssuesUpdatedSince(Long rootId, Instant since) {
		Map<String, String> filters = new LinkedHashMap<>(scopeFilter(rootId));
		filters.put("updated_on", ">=" + since.truncatedTo(ChronoUnit.SECONDS));
		Map<Long, Map<String, Object>> issues = listIssues(filters);
		debugLog("Issues updated since " + since + " fetched: " + issues.size());
		return issues;
	}

	/**
	 * チケットの件数（total_count）を取得します（クローズ済みを含む、サブプロジェクトは含まない）。
	 *
	 * @param rootId 親（ルート）チケットのID（null ならプロジェクト全体。指定すればその子孫の件数）
	 * @return 件数（応答に total_count がなければ -1）
	 */
	@SuppressWarnings("rawtypes")
	public int countIssues(Long rootId) {
		Map body = getIssuePage(scopeFilter(rootId), 1, 0);
		return body != null && body.get("total_count") instanceof Number n ? n.intValue() : -1;
	}

	private static Map<String, String> scopeFilter(Long rootId) {
		return rootId == null ? Map.of() : Map.of("parent_id", "~" + rootId);
	}

	/**
	 * チケットの一覧から、指定したチケットの子孫（親をたどると指定したチケットに着くもの）だけを返します（順序は保持）。
	 *
	 * @param issues チケットID → チケット情報
	 * @param rootId 親（ルート）チケットのID
	 * @return 子孫のチケット（指定したチケット自身は含まない）
	 */
	public static Map<Long, Map<String, Object>> descendantsOf(Map<Long, Map<String, Object>> issues, long rootId) {
		Map<Long, Boolean> memo = new HashMap<>();
		Map<Long, Map<String, Object>> result = new LinkedHashMap<>();
		for (Map.Entry<Long, Map<String, Object>> entry : issues.entrySet()) {
			if (entry.getKey() != rootId && isDescendant(entry.getKey(), issues, rootId, memo)) {
				result.put(entry.getKey(), entry.getValue());
			}
		}
		return result;
	}

	private static boolean isDescendant(Long id, Map<Long, Map<String, Object>> issues, long rootId,
			Map<Long, Boolean> memo) {
		List<Long> path = new ArrayList<>();
		Set<Long> seen = new HashSet<>();
		Long current = id;
		boolean found = false;
		while (true) {
			Boolean known = memo.get(current);
			if (known != null) {
				found = known;
				break;
			}
			if (!seen.add(current)) {
				break; // 親子が循環している
			}
			path.add(current);
			Long parent = parentId(issues.get(current));
			if (parent == null) {
				break;
			}
			if (parent == rootId) {
				found = true;
				break;
			}
			if (!issues.containsKey(parent)) {
				break;
			}
			current = parent;
		}
		for (Long visited : path) {
			memo.put(visited, found);
		}
		return found;
	}

	private static Long parentId(Map<String, Object> issue) {
		if (issue != null && issue.get("parent") instanceof Map<?, ?> parent && parent.get(RESPONSE_ID_KEY) instanceof Number n) {
			return n.longValue();
		}
		return null;
	}

	/**
	 * 同期先プロジェクトのチケットを、条件を加えてページングで全件取得します（クローズ済みを含む、サブプロジェクトは含まない）。
	 */
	@SuppressWarnings({ "rawtypes", "unchecked" })
	private Map<Long, Map<String, Object>> listIssues(Map<String, String> filters) {
		Map<Long, Map<String, Object>> issues = new LinkedHashMap<>();
		int offset = 0;
		while (true) {
			Map body = getIssuePage(filters, PAGE_SIZE, offset);
			List<?> page = body != null && body.get("issues") instanceof List<?> list ? list : List.of();
			for (Object element : page) {
				if (element instanceof Map issue && issue.get(RESPONSE_ID_KEY) instanceof Number id) {
					issues.put(id.longValue(), (Map<String, Object>) issue);
				}
			}
			int total = body != null && body.get("total_count") instanceof Number n ? n.intValue() : -1;
			offset += page.size();
			if (page.isEmpty() || (total >= 0 && offset >= total) || (total < 0 && page.size() < PAGE_SIZE)) {
				break;
			}
		}
		return issues;
	}

	/**
	 * チケットの一覧の1ページを取得します。
	 */
	@SuppressWarnings("rawtypes")
	private Map getIssuePage(Map<String, String> filters, int limit, int offset) {
		if (projectId == null || projectId.isBlank()) {
			throw new IllegalStateException("redmine.project-id is not configured");
		}
		UriComponentsBuilder builder = UriComponentsBuilder.fromUriString(baseUrl + ISSUES_ENDPOINT)
				.queryParam("project_id", projectId)
				.queryParam("subproject_id", "!*")
				.queryParam("status_id", "*");
		filters.forEach(builder::queryParam);
		URI uri = builder
				.queryParam("limit", limit)
				.queryParam("offset", offset)
				.encode()
				.build()
				.toUri();
		debugLog("Request URL: GET " + uri);
		return restTemplate.exchange(uri, HttpMethod.GET, buildEntity(null), Map.class).getBody();
	}

	/**
	 * トラッカー一覧を取得します（GET /trackers.json）。
	 *
	 * @return トラッカー名 → トラッカーID
	 */
	@SuppressWarnings("rawtypes")
	public Map<String, Long> listTrackers() {
		String url = baseUrl + "/trackers.json";
		debugLog("Request URL: GET " + url);
		ResponseEntity<Map> response = restTemplate.exchange(url, HttpMethod.GET, buildEntity(null), Map.class);
		Map<String, Long> trackers = new LinkedHashMap<>();
		Map body = response.getBody();
		if (body == null || !(body.get("trackers") instanceof List<?> list)) {
			return trackers;
		}
		for (Object element : list) {
			if (element instanceof Map tracker && tracker.get("id") instanceof Number id
					&& tracker.get("name") != null) {
				trackers.put(String.valueOf(tracker.get("name")), id.longValue());
			}
		}
		debugLog("Trackers: " + trackers);
		return trackers;
	}

	/**
	 * API キーのユーザーのIDを取得します（GET /users/current.json）。
	 *
	 * @return ユーザーID
	 * @throws IllegalStateException 応答にユーザーIDがない場合
	 * @throws org.springframework.web.client.RestClientException 通信・4xx/5xx の場合
	 */
	@SuppressWarnings("rawtypes")
	public Long getCurrentUserId() {
		String url = baseUrl + "/users/current.json";
		debugLog("Request URL: GET " + url);
		ResponseEntity<Map> response = restTemplate.exchange(url, HttpMethod.GET, buildEntity(null), Map.class);
		Map body = response.getBody();
		if (body != null && body.get("user") instanceof Map user && user.get("id") instanceof Number id) {
			debugLog("Current user: id=" + id + " login=" + user.get("login"));
			return id.longValue();
		}
		throw new IllegalStateException("/users/current.json の応答にユーザーIDがありません");
	}

	/**
	 * 同期先プロジェクトの数値IDを取得します。
	 * <p>
	 * 設定のprojectIdが数値ならそのまま、識別子（文字列）なら
	 * GET /projects/{identifier}.json で解決します（結果はキャッシュ）。
	 * </p>
	 *
	 * @return プロジェクトの数値ID（解決できない場合はnull）
	 */
	@SuppressWarnings("rawtypes")
	public Long getProjectNumericId() {
		if (projectNumericId != null) {
			return projectNumericId;
		}
		if (projectId == null || projectId.isBlank()) {
			return null;
		}
		if (projectId.chars().allMatch(Character::isDigit)) {
			projectNumericId = Long.parseLong(projectId);
			return projectNumericId;
		}
		String url = baseUrl + "/projects/" + projectId + ".json";
		debugLog("Request URL: GET " + url);
		ResponseEntity<Map> response = restTemplate.exchange(url, HttpMethod.GET, buildEntity(null), Map.class);
		Map body = response.getBody();
		if (body != null && body.get("project") instanceof Map project && project.get("id") instanceof Number id) {
			projectNumericId = id.longValue();
		}
		return projectNumericId;
	}

	/**
	 * ユーザーを全件取得します（有効・登録・ロックのすべて。管理者の API キーが必要）。
	 * <p>
	 * {@code GET /users.json?status=N&limit=100&offset=...} を状態（1=有効, 2=登録, 3=ロック）ごとにページングして取得します。
	 * </p>
	 *
	 * @return ユーザーID → ユーザー情報（取得順）
	 */
	public Map<Long, Map<String, Object>> listUsers() {
		// 一覧の応答に status が含まれない Redmine があるため、状態ごとに取得して status を補う
		Map<Long, Map<String, Object>> users = new LinkedHashMap<>();
		for (int status : USER_STATUSES) {
			for (Map.Entry<Long, Map<String, Object>> entry : listPaged("/users.json", "users",
					Map.of("status", String.valueOf(status))).entrySet()) {
				entry.getValue().putIfAbsent("status", status);
				users.put(entry.getKey(), entry.getValue());
			}
		}
		debugLog("Users fetched: " + users.size());
		return users;
	}

	/**
	 * グループを全件取得します（メンバーを含む。管理者の API キーが必要）。
	 * <p>
	 * {@code GET /groups.json} で一覧を取得し、各グループの {@code GET /groups/{id}.json?include=users}
	 * で "users"（メンバー）を補います。
	 * </p>
	 *
	 * @return グループID → グループ情報（"users" にメンバーの一覧）
	 */
	@SuppressWarnings({ "rawtypes", "unchecked" })
	public Map<Long, Map<String, Object>> listGroups() {
		Map<Long, Map<String, Object>> groups = listPaged("/groups.json", "groups", Map.of());
		for (Map.Entry<Long, Map<String, Object>> entry : groups.entrySet()) {
			String url = baseUrl + "/groups/" + entry.getKey() + ".json?include=users";
			debugLog("Request URL: GET " + url);
			ResponseEntity<Map> response = restTemplate.exchange(url, HttpMethod.GET, buildEntity(null), Map.class);
			Map body = response.getBody();
			if (body != null && body.get("group") instanceof Map group) {
				Map<String, Object> merged = new LinkedHashMap<>(entry.getValue());
				merged.putAll((Map<String, Object>) group);
				entry.setValue(merged);
			}
		}
		debugLog("Groups fetched: " + groups.size());
		return groups;
	}

	/**
	 * チケットのステータス一覧を取得します（GET /issue_statuses.json）。
	 *
	 * @return ステータス名 → ステータスID
	 */
	@SuppressWarnings("rawtypes")
	public Map<String, Long> listIssueStatuses() {
		String url = baseUrl + "/issue_statuses.json";
		debugLog("Request URL: GET " + url);
		ResponseEntity<Map> response = restTemplate.exchange(url, HttpMethod.GET, buildEntity(null), Map.class);
		Map<String, Long> statuses = new LinkedHashMap<>();
		Map body = response.getBody();
		if (body == null || !(body.get("issue_statuses") instanceof List<?> list)) {
			return statuses;
		}
		for (Object element : list) {
			if (element instanceof Map status && status.get("id") instanceof Number id && status.get("name") != null) {
				statuses.put(String.valueOf(status.get("name")), id.longValue());
			}
		}
		debugLog("Issue statuses: " + statuses);
		return statuses;
	}

	/**
	 * 終了したチケット扱い（is_closed=true）のステータスIDを取得します（GET /issue_statuses.json）。
	 *
	 * @return ステータスID（ID順）
	 */
	@SuppressWarnings("rawtypes")
	public Set<Long> listClosedIssueStatusIds() {
		String url = baseUrl + "/issue_statuses.json";
		debugLog("Request URL: GET " + url);
		ResponseEntity<Map> response = restTemplate.exchange(url, HttpMethod.GET, buildEntity(null), Map.class);
		Set<Long> closed = new TreeSet<>();
		Map body = response.getBody();
		if (body == null || !(body.get("issue_statuses") instanceof List<?> list)) {
			return closed;
		}
		for (Object element : list) {
			if (element instanceof Map status && status.get("id") instanceof Number id
					&& Boolean.TRUE.equals(status.get("is_closed"))) {
				closed.add(id.longValue());
			}
		}
		debugLog("Closed issue statuses: " + closed);
		return closed;
	}

	/**
	 * トラッカーの詳細を取得します（GET /trackers.json。参照用シートの出力に使用）。
	 * <p>
	 * 各要素は id, name, default_status, description、Redmine 5 以降は enabled_standard_fields
	 * （このトラッカーで使う標準フィールド）を含みます。
	 * </p>
	 *
	 * @return トラッカー（Redmine の並び順）
	 */
	public List<Map<String, Object>> listTrackerDetails() {
		return getList("/trackers.json", "trackers");
	}

	/**
	 * チケットのステータスの詳細を取得します（GET /issue_statuses.json。参照用シートの出力に使用）。
	 *
	 * @return ステータス（id, name, is_closed。Redmine の並び順）
	 */
	public List<Map<String, Object>> listIssueStatusDetails() {
		return getList("/issue_statuses.json", "issue_statuses");
	}

	/**
	 * カスタムフィールドの定義を取得します（GET /custom_fields.json。管理者の API キーが必要）。
	 * <p>
	 * 各要素は id, name, customized_type, field_format, is_required, multiple, default_value,
	 * possible_values（リストの選択肢 {value, label}）、trackers（チケットのカスタムフィールドを使うトラッカー）などを含みます。
	 * </p>
	 *
	 * @return カスタムフィールド（Redmine の並び順）
	 */
	public List<Map<String, Object>> listCustomFields() {
		return getList("/custom_fields.json", "custom_fields");
	}

	/**
	 * ページングしない一覧を取得します。
	 */
	@SuppressWarnings({ "rawtypes", "unchecked" })
	private List<Map<String, Object>> getList(String path, String listKey) {
		String url = baseUrl + path;
		debugLog("Request URL: GET " + url);
		ResponseEntity<Map> response = restTemplate.exchange(url, HttpMethod.GET, buildEntity(null), Map.class);
		List<Map<String, Object>> result = new ArrayList<>();
		Map body = response.getBody();
		if (body != null && body.get(listKey) instanceof List<?> list) {
			for (Object element : list) {
				if (element instanceof Map item) {
					result.add(new LinkedHashMap<>((Map<String, Object>) item));
				}
			}
		}
		debugLog(listKey + " fetched: " + result.size());
		return result;
	}

	/**
	 * ユーザーを作成します（POST /users.json）。
	 *
	 * @param user ユーザー情報
	 * @return 作成されたユーザーのID（取得できない場合はnull）
	 */
	public Long createUser(Map<String, Object> user) {
		return post("/users.json", "user", user);
	}

	/**
	 * ユーザーを作成します（POST /users.json）。"user" の外に送る項目（個人設定 "pref"、"send_information"）付き。
	 *
	 * @param user ユーザー情報
	 * @param extras "user" と並べて送る項目
	 * @return 作成されたユーザーのID（取得できない場合はnull）
	 */
	public Long createUser(Map<String, Object> user, Map<String, Object> extras) {
		return post("/users.json", "user", user, extras);
	}

	/**
	 * ユーザーを更新します（PUT /users/{id}.json）。
	 *
	 * @param userId ユーザーID
	 * @param user 更新する項目
	 */
	public void updateUser(Long userId, Map<String, Object> user) {
		put("/users/" + userId + ".json", "user", user);
	}

	/**
	 * ユーザーを更新します（PUT /users/{id}.json）。"user" の外に送る項目（個人設定 "pref"、"send_information"）付き。
	 *
	 * @param userId ユーザーID
	 * @param user 更新する項目
	 * @param extras "user" と並べて送る項目
	 */
	public void updateUser(Long userId, Map<String, Object> user, Map<String, Object> extras) {
		put("/users/" + userId + ".json", "user", user, extras);
	}

	/**
	 * プロジェクトを全件取得します（GET /projects.json。ページング）。
	 *
	 * @return プロジェクトID → プロジェクト情報（identifier・name など）
	 */
	public Map<Long, Map<String, Object>> listProjects() {
		return listPaged("/projects.json", "projects", Map.of());
	}

	/**
	 * グループを作成します（POST /groups.json）。
	 *
	 * @param group グループ情報（name, user_ids）
	 * @return 作成されたグループのID（取得できない場合はnull）
	 */
	public Long createGroup(Map<String, Object> group) {
		return post("/groups.json", "group", group);
	}

	/**
	 * グループを更新します（PUT /groups/{id}.json）。
	 *
	 * @param groupId グループID
	 * @param group 更新する項目（name, user_ids）
	 */
	public void updateGroup(Long groupId, Map<String, Object> group) {
		put("/groups/" + groupId + ".json", "group", group);
	}

	@SuppressWarnings("rawtypes")
	private Long post(String path, String rootKey, Map<String, Object> content) {
		return post(path, rootKey, content, Map.of());
	}

	private Long post(String path, String rootKey, Map<String, Object> content, Map<String, Object> extra) {
		String url = baseUrl + path;
		Map<String, Object> requestBody = new LinkedHashMap<>(extra);
		requestBody.put(rootKey, content);
		debugLog("Request URL: POST " + url);
		debugLog("Request body: " + formatBodyForLog(maskPassword(requestBody)));
		ResponseEntity<Map> response = restTemplate.postForEntity(url, buildEntity(requestBody), Map.class);
		debugLog("Response status: " + response.getStatusCode());
		Map body = response.getBody();
		if (body != null && body.get(rootKey) instanceof Map created && created.get(RESPONSE_ID_KEY) instanceof Number id) {
			return id.longValue();
		}
		return null;
	}

	private void put(String path, String rootKey, Map<String, Object> content) {
		put(path, rootKey, content, Map.of());
	}

	private void put(String path, String rootKey, Map<String, Object> content, Map<String, Object> extra) {
		String url = baseUrl + path;
		Map<String, Object> requestBody = new LinkedHashMap<>(extra);
		requestBody.put(rootKey, content);
		debugLog("Request URL: PUT " + url);
		debugLog("Request body: " + formatBodyForLog(maskPassword(requestBody)));
		restTemplate.put(url, buildEntity(requestBody));
	}

	/**
	 * total_count に達するまでページングして一覧を取得します。
	 */
	@SuppressWarnings({ "rawtypes", "unchecked" })
	private Map<Long, Map<String, Object>> listPaged(String path, String listKey, Map<String, String> params) {
		Map<Long, Map<String, Object>> result = new LinkedHashMap<>();
		int offset = 0;
		while (true) {
			UriComponentsBuilder builder = UriComponentsBuilder.fromUriString(baseUrl + path);
			params.forEach(builder::queryParam);
			URI uri = builder.queryParam("limit", PAGE_SIZE).queryParam("offset", offset).encode().build().toUri();
			debugLog("Request URL: GET " + uri);
			ResponseEntity<Map> response = restTemplate.exchange(uri, HttpMethod.GET, buildEntity(null), Map.class);
			Map body = response.getBody();
			List<?> page = body != null && body.get(listKey) instanceof List<?> list ? list : List.of();
			int before = result.size();
			for (Object element : page) {
				if (element instanceof Map item && item.get(RESPONSE_ID_KEY) instanceof Number id) {
					result.put(id.longValue(), new LinkedHashMap<>((Map<String, Object>) item));
				}
			}
			int total = body != null && body.get("total_count") instanceof Number n ? n.intValue() : -1;
			offset += page.size();
			// ページングに対応しない一覧（/groups.json）は同じ内容が返るので、新しい要素がなければ終了
			if (page.isEmpty() || result.size() == before || (total >= 0 && offset >= total)
					|| (total < 0 && page.size() < PAGE_SIZE)) {
				break;
			}
		}
		return result;
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> maskPassword(Map<String, Object> body) {
		Map<String, Object> masked = new LinkedHashMap<>();
		for (Map.Entry<String, Object> entry : body.entrySet()) {
			if (entry.getValue() instanceof Map<?, ?> inner && inner.containsKey("password")) {
				Map<String, Object> copy = new LinkedHashMap<>((Map<String, Object>) inner);
				copy.put("password", "********");
				masked.put(entry.getKey(), copy);
			} else {
				masked.put(entry.getKey(), entry.getValue());
			}
		}
		return masked;
	}

	/**
	 * 任意の GET の応答（JSON の最上位）を取得します（全内容のバックアップで使用）。
	 *
	 * @param path ベースURLからのパス（例: {@code /projects/abc/versions.json}。クエリを含めない）
	 * @param params クエリパラメータ（書いた順）
	 * @return 応答の本文（空なら空の Map）
	 * @throws org.springframework.web.client.RestClientResponseException 4xx/5xx の場合
	 */
	@SuppressWarnings({ "rawtypes", "unchecked" })
	public Map<String, Object> getJson(String path, Map<String, ?> params) {
		UriComponentsBuilder builder = UriComponentsBuilder.fromUriString(baseUrl + path);
		if (params != null) {
			params.forEach(builder::queryParam);
		}
		URI uri = builder.encode().build().toUri();
		debugLog("Request URL: GET " + uri);
		ResponseEntity<Map> response = restTemplate.exchange(uri, HttpMethod.GET, buildEntity(null), Map.class);
		Map body = response.getBody();
		return body == null ? new LinkedHashMap<>() : (Map<String, Object>) body;
	}

	/**
	 * パスの各部分を URL エンコードして GET の応答を取得します（Wiki のページ名など、/ や ? を含みうる名前に使用）。
	 *
	 * @param segments ベースURLからのパスの各部分（例: {@code projects}, {@code abc}, {@code wiki}, {@code ページ名.json}）
	 * @param params クエリパラメータ
	 * @return 応答の本文（空なら空の Map）
	 */
	@SuppressWarnings({ "rawtypes", "unchecked" })
	public Map<String, Object> getJsonBySegments(List<String> segments, Map<String, ?> params) {
		UriComponentsBuilder builder = UriComponentsBuilder.fromUriString(baseUrl)
				.pathSegment(segments.toArray(new String[0]));
		if (params != null) {
			params.forEach(builder::queryParam);
		}
		URI uri = builder.encode().build().toUri();
		debugLog("Request URL: GET " + uri);
		ResponseEntity<Map> response = restTemplate.exchange(uri, HttpMethod.GET, buildEntity(null), Map.class);
		Map body = response.getBody();
		return body == null ? new LinkedHashMap<>() : (Map<String, Object>) body;
	}

	/**
	 * 添付ファイルをダウンロードしてファイルに保存します（{@code GET /attachments/download/{id}}、API キー付き）。
	 * <p>
	 * 応答はメモリに溜めずにファイルへ書き込みます（{@link #setDownloadRequestFactory} の設定がある場合）。
	 * </p>
	 *
	 * @param attachmentId 添付ファイルのID
	 * @param target 保存先（親フォルダは作成済みであること。既にあれば上書き）
	 * @return 保存したバイト数
	 * @throws org.springframework.web.client.RestClientException 取得に失敗した場合
	 */
	public long downloadAttachment(long attachmentId, java.nio.file.Path target) {
		String url = baseUrl + "/attachments/download/" + attachmentId;
		debugLog("Request URL: GET " + url + " -> " + target);
		RestTemplate template = downloadRequestFactory != null ? new RestTemplate(downloadRequestFactory) : restTemplate;
		Long size = template.execute(URI.create(url), HttpMethod.GET, request -> {
			request.getHeaders().set(CONNECTION_HEADER, CONNECTION_CLOSE);
			if (apiKey != null && !apiKey.isBlank()) {
				request.getHeaders().set(API_KEY_HEADER, apiKey);
			}
		}, response -> {
			try (java.io.InputStream in = response.getBody()) {
				return java.nio.file.Files.copy(in, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
			}
		});
		return size == null ? 0 : size;
	}

	/**
	 * 添付ファイルのダウンロードに使う（応答をバッファしない）リクエストファクトリを設定します。
	 *
	 * @param factory リクエストファクトリ（null なら通常の RestTemplate を使う）
	 */
	public void setDownloadRequestFactory(ClientHttpRequestFactory factory) {
		this.downloadRequestFactory = factory;
	}

	/**
	 * プロジェクトIDを取得します。
	 *
	 * @return プロジェクトID
	 */
	public String getProjectId() {
		return projectId;
	}

	/**
	 * ベースURLを取得します。
	 *
	 * @return ベースURL
	 */
	public String getBaseUrl() {
		return baseUrl;
	}

	/**
	 * @return 接続方法の説明（プロキシ host:port と認証の有無、または直接接続。パスワードは含まない）
	 */
	public String getConnectionDescription() {
		return connectionDescription;
	}

	/**
	 * @param connectionDescription 接続方法の説明
	 */
	public void setConnectionDescription(String connectionDescription) {
		this.connectionDescription = connectionDescription;
	}

	/**
	 * ロガーを設定します。
	 *
	 * @param logger ファイルロガー
	 */
	public void setLogger(FileLogger logger) {
		this.logger = logger;
	}

	/**
	 * HTTPエンティティを構築します。
	 *
	 * @param body リクエストボディ
	 * @return HTTPエンティティ
	 */
	private HttpEntity<Map<String, Object>> buildEntity(Map<String, Object> body) {
		HttpHeaders headers = new HttpHeaders();
		headers.setContentType(MediaType.APPLICATION_JSON);
		headers.set(CONNECTION_HEADER, CONNECTION_CLOSE);
		if (apiKey != null && !apiKey.isBlank()) {
			headers.set(API_KEY_HEADER, apiKey);
		}
		return new HttpEntity<>(body, headers);
	}

	/**
	 * ベースURLを正規化します（末尾のスラッシュを削除）。
	 *
	 * @param base ベースURL
	 * @return 正規化されたURL
	 */
	private static String normalizeBaseUrl(String base) {
		if (base != null && base.endsWith("/")) {
			return base.substring(0, base.length() - 1);
		}
		return base;
	}

	/**
	 * デバッグログを出力します。
	 *
	 * @param message ログメッセージ
	 */
	private void debugLog(String message) {
		if (logger != null) {
			logger.debug(message);
		}
	}

	/**
	 * リクエストボディをログ出力用にフォーマットします。
	 *
	 * @param body リクエストボディ
	 * @return フォーマットされた文字列
	 */
	private String formatBodyForLog(Map<String, Object> body) {
		if (body == null) {
			return "null";
		}
		return body.toString();
	}
}
