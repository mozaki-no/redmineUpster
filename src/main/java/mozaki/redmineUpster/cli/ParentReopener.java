package mozaki.redmineUpster.cli;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import mozaki.redmineUpster.service.RedmineClient;

/**
 * 完了済みの親チケットの再オープン（設定 sync.reopenParents）。
 * <p>
 * Redmine は完了した親チケットの下に未完了の子チケットを追加・更新できず（422）、完了した祖先がある
 * チケットは未完了に戻せません。そのため、未完了のチケットを書き込む直前に、親チケットとその祖先のうち
 * 完了しているものを浅い階層から順に未完了のステータスへ戻します（ルートチケットとその祖先も含む）。
 * </p>
 * <p>
 * 1回の {@link SyncExecutor#execute} ごとに作り、同期中の作成・更新・再オープンを反映した
 * 親子関係とステータスを保持します（dry-run の作成予定は負の仮ID）。
 * </p>
 */
final class ParentReopener {

    /**
     * 再オープンの設定（解決済み）。
     *
     * @param statusId 再オープンするときのステータスID（未完了のステータス）
     * @param closedStatusIds 終了ステータスのID
     * @param alreadyReopened dry-run で、前のファイルの同期で再オープンする予定にしたチケット（実際の同期では使わない）
     */
    record Settings(long statusId, Set<Long> closedStatusIds, Set<Long> alreadyReopened) {
    }

    /** 再オープンできなかった場合の例外（メッセージは「エラー理由」に書く理由） */
    static final class ReopenFailedException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        ReopenFailedException(String reason) {
            super(reason);
        }
    }

    private final Settings settings;
    private final RedmineClient client;
    private final boolean dryRun;
    private final FileLogger logger;
    /** チケットの現在の状態（同期中の変更を反映） */
    private final Map<Long, ParentAutoCloser.Node> nodes;
    /** 個別に取得できなかったチケット（祖先の探索をここで終える） */
    private final Set<Long> missing = new HashSet<>();
    private final Set<Long> reopened = new LinkedHashSet<>();
    /** 再オープンできなかったチケット → 理由（兄弟の行で API を繰り返さない） */
    private final Map<Long, String> failures = new HashMap<>();

    /**
     * @param issues 同期開始時に取得したチケット（チケットID → チケット情報）
     */
    ParentReopener(Settings settings, Map<Long, Map<String, Object>> issues, RedmineClient client, boolean dryRun,
            FileLogger logger) {
        this.settings = settings;
        this.client = client;
        this.dryRun = dryRun;
        this.logger = logger;
        this.nodes = new LinkedHashMap<>();
        ParentAutoCloser.nodes(issues).forEach(this::putFetched);
    }

    /**
     * 書き込むチケットが未完了なら、親チケットとその祖先のうち完了しているものを再オープンします。
     *
     * @param item 書き込む行
     * @param planned 書き込み後の状態（親・送信するステータス）
     * @throws ReopenFailedException 再オープンできなかった場合（この行は書き込まない）
     */
    void reopenAncestors(DiffItem item, SyncResult.PlannedIssue planned) {
        Long statusId = planned.statusId();
        if (statusId == null && nodes.containsKey(planned.issueId())) {
            statusId = nodes.get(planned.issueId()).statusId();
        }
        if (isClosed(statusId)) {
            return;
        }
        // 親 → 祖先の順に集め、浅い階層から順に再オープンする
        List<Long> closed = new ArrayList<>();
        Set<Long> visited = new HashSet<>();
        visited.add(planned.issueId());
        Long current = planned.parentId();
        while (current != null && visited.add(current)) {
            ParentAutoCloser.Node node = node(current);
            if (node == null) {
                break;
            }
            if (isClosed(node.statusId())) {
                closed.add(0, current);
            }
            current = node.parentId();
        }
        for (Long id : closed) {
            reopen(id, item);
        }
    }

    /**
     * 作成・更新したチケットの状態を反映します（dry-run では予定）。
     */
    void record(SyncResult.PlannedIssue planned) {
        ParentAutoCloser.Node current = nodes.get(planned.issueId());
        Long statusId = planned.statusId() != null ? planned.statusId()
                : current != null ? current.statusId() : null;
        nodes.put(planned.issueId(), new ParentAutoCloser.Node(planned.parentId(), statusId, planned.subject()));
        if (isClosed(statusId)) {
            reopened.remove(planned.issueId());
        }
    }

    /** @return 再オープンした（dry-run では再オープンする予定の）チケットID */
    Set<Long> reopenedIssueIds() {
        return reopened;
    }

    private void reopen(Long id, DiffItem item) {
        if (failures.containsKey(id)) {
            throw new ReopenFailedException(failures.get(id));
        }
        ParentAutoCloser.Node node = nodes.get(id);
        String label = "#" + id + (node.subject() != null ? " 「" + node.subject() + "」" : "");
        String detail = "status_id=" + settings.statusId() + "。未完了の子チケット " + item.label()
                + " を追加・更新するため";
        if (dryRun) {
            logger.info("DRY_RUN REOPEN " + label + " (" + detail + ")");
        } else {
            String failure = null;
            try {
                Map<String, Object> payload = new HashMap<>();
                payload.put("status_id", settings.statusId());
                logger.debug("API Request: PUT " + client.getBaseUrl() + "/issues/" + id + ".json (reopen)");
                client.updateIssue(id, payload);
                if (isStillClosed(id)) {
                    failure = "ステータスが変わりませんでした。API キーのユーザーのロールで status_id=" + settings.statusId()
                            + " への変更がワークフローで許可されているか確認してください";
                }
            } catch (RuntimeException ex) {
                failure = SyncExecutor.errorReason(ex);
            }
            if (failure != null) {
                String reason = "親チケット" + label + " を再オープンできませんでした: " + failure;
                failures.put(id, reason);
                throw new ReopenFailedException(reason);
            }
            logger.info("reopened parent " + label + " (" + detail + ")");
        }
        nodes.put(id, new ParentAutoCloser.Node(node.parentId(), settings.statusId(), node.subject()));
        reopened.add(id);
    }

    /**
     * 再オープンが反映されていないかどうかを確認します（Redmine はワークフローで許可されないステータスの変更を
     * エラーにせず無視するため）。確認できない場合は反映されたものとして扱います。
     */
    private boolean isStillClosed(Long id) {
        try {
            return isClosed(IssueComparator.nestedId(client.getIssue(id), "status"));
        } catch (RuntimeException ex) {
            logger.debug("再オープンの結果を確認できません: #" + id + " " + ex.getMessage());
            return false;
        }
    }

    /**
     * チケットの状態を返します。取得済みの一覧にないチケット（ルートチケットとその祖先など）は個別に取得します。
     *
     * @return 状態（取得できない場合は null）
     */
    private ParentAutoCloser.Node node(Long id) {
        ParentAutoCloser.Node node = nodes.get(id);
        if (node != null || missing.contains(id)) {
            return node;
        }
        Map<String, Object> issue = null;
        try {
            issue = client.getIssue(id);
        } catch (RuntimeException ex) {
            logger.debug("親チケット #" + id + " を取得できません: " + ex.getMessage());
        }
        if (issue == null || issue.isEmpty()) {
            missing.add(id);
            return null;
        }
        ParentAutoCloser.nodes(Map.of(id, issue)).forEach(this::putFetched);
        return nodes.get(id);
    }

    private void putFetched(Long id, ParentAutoCloser.Node node) {
        boolean planned = dryRun && settings.alreadyReopened().contains(id);
        nodes.put(id, planned ? new ParentAutoCloser.Node(node.parentId(), settings.statusId(), node.subject())
                : node);
    }

    private boolean isClosed(Long statusId) {
        return statusId != null && settings.closedStatusIds().contains(statusId);
    }
}
