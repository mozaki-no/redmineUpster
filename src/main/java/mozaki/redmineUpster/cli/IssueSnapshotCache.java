package mozaki.redmineUpster.cli;

import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

import mozaki.redmineUpster.service.RedmineClient;

/**
 * ファイルごとの同期で使うチケットの一覧を、1回の実行中だけメモリで再利用するクラス。
 * <p>
 * 範囲（ルートチケットごと、またはプロジェクト全体）ごとに最初の1回だけ全件を取得し、2回目以降は
 * 更新日時（updated_on）で変更のあったチケットだけを取得して反映します。一覧に入れるのは Redmine の応答だけで、
 * 送信した内容は入れません（失敗した変更は反映されず、親の日付・進捗率の再計算などサーバー側の変更は反映される）。
 * 変更分だけでは正しい一覧にならない可能性がある場合（削除・範囲外からの移動・更新日時がないなど）は全件を取得し直します。
 * dry-run では Redmine を変更しないため、取得済みの一覧をそのまま使います。
 * </p>
 */
final class IssueSnapshotCache {

    /** 変更分の取得の開始日時を、一覧の最も新しい更新日時からさかのぼる時間（取得中の変更・時刻のずれの分） */
    private static final Duration MARGIN = Duration.ofSeconds(60);

    /** 取得済みの一覧 */
    private static final class Snapshot {
        private Map<Long, Map<String, Object>> issues;
        /** サーバーの件数と一覧の件数の差（通常は0。別プロジェクトの祖先を持つチケットなどで差が出る。確認できなければ null） */
        private Integer countOffset;
        /** 直前の取得にかかった時間 */
        private Duration fetchTime;
    }

    /** 全件を取得し直す理由 */
    private static final class RefetchException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        RefetchException(String reason) {
            super(reason);
        }
    }

    /** 範囲（ルートチケットのID。null はプロジェクト全体）→ 一覧 */
    private final Map<Long, Snapshot> snapshots = new HashMap<>();
    private int fullFetches;
    private int deltaFetches;

    /**
     * 範囲のチケットの一覧を返します。
     *
     * @param rootId ルートチケットのID（null ならプロジェクト全体）
     * @param rootIssue 検証で取得したルートチケット（null可。更新日時を変更分の取得の起点に使う）
     * @param reusable 同じ範囲をほかのファイルでも使う場合は true（false なら件数を確認しない）
     * @param dryRun ドライランの場合は true（取得済みの一覧をそのまま使う）
     * @return チケットID → チケット情報（呼び出し側で変更してよい新しい Map）
     */
    Map<Long, Map<String, Object>> get(Long rootId, Map<String, Object> rootIssue, boolean reusable, boolean dryRun,
            RedmineClient client, FileLogger logger) {
        Snapshot snapshot = snapshots.get(rootId);
        if (snapshot != null && !dryRun) {
            try {
                refresh(snapshot, rootId, rootIssue, client, logger);
            } catch (RefetchException e) {
                logger.info("取得済みのチケット一覧を使えないため、全件を取得し直します: " + e.getMessage());
                snapshot = null;
            }
        }
        if (snapshot == null) {
            snapshot = fetchAll(rootId, reusable && !dryRun, client, logger);
            snapshots.put(rootId, snapshot);
        }
        return new LinkedHashMap<>(snapshot.issues);
    }

    /** @return 全件を取得した回数 */
    int fullFetches() {
        return fullFetches;
    }

    /** @return 変更分だけを取得した回数 */
    int deltaFetches() {
        return deltaFetches;
    }

    private Snapshot fetchAll(Long rootId, boolean count, RedmineClient client, FileLogger logger) {
        Snapshot snapshot = new Snapshot();
        long start = System.nanoTime();
        fullFetches++;
        snapshot.issues = new LinkedHashMap<>(
                rootId == null ? client.listProjectIssues() : client.listIssueDescendants(rootId));
        snapshot.fetchTime = Duration.ofNanos(System.nanoTime() - start);
        if (count) {
            try {
                int total = client.countIssues(rootId);
                snapshot.countOffset = total < 0 ? null : total - snapshot.issues.size();
            } catch (RuntimeException e) {
                logger.debug("チケットの件数を取得できません: " + e.getMessage());
            }
        }
        return snapshot;
    }

    /**
     * 変更のあったチケットだけを取得して、一覧に反映します。
     *
     * @throws RefetchException 全件を取得し直す必要がある場合
     */
    private void refresh(Snapshot snapshot, Long rootId, Map<String, Object> rootIssue, RedmineClient client,
            FileLogger logger) {
        if (snapshot.countOffset == null) {
            throw new RefetchException("チケットの件数を確認できません");
        }
        Instant since = since(snapshot, rootIssue);
        long start = System.nanoTime();
        Map<Long, Map<String, Object>> changed;
        deltaFetches++;
        try {
            changed = client.listIssuesUpdatedSince(rootId, since);
        } catch (RuntimeException e) {
            throw new RefetchException("変更のあったチケットを取得できません: " + e.getMessage());
        }
        for (Map.Entry<Long, Map<String, Object>> entry : snapshot.issues.entrySet()) {
            // 起点より後に更新済みのチケットは必ず返るはず（返らなければ、削除・範囲外への移動・フィルタの異常）
            if (!changed.containsKey(entry.getKey()) && !instant(entry.getValue(), "updated_on").isBefore(since)) {
                throw new RefetchException("チケット #" + entry.getKey() + " が変更分にありません（削除・移動など）");
            }
        }
        for (Map.Entry<Long, Map<String, Object>> entry : changed.entrySet()) {
            if (snapshot.issues.containsKey(entry.getKey())) {
                continue;
            }
            Instant created = instant(entry.getValue(), "created_on");
            if (created == null || created.isBefore(since)) {
                // 範囲外から移動してきたチケット。その子孫は更新日時が変わらないため、変更分には含まれない
                throw new RefetchException("チケット #" + entry.getKey() + " が範囲外から移動してきました");
            }
        }
        Map<Long, Map<String, Object>> merged = new LinkedHashMap<>(snapshot.issues);
        merged.putAll(changed);
        if (rootId != null) {
            merged = RedmineClient.descendantsOf(merged, rootId);
        }
        int total;
        try {
            total = client.countIssues(rootId);
        } catch (RuntimeException e) {
            throw new RefetchException("チケットの件数を取得できません: " + e.getMessage());
        }
        if (total != merged.size() + snapshot.countOffset) {
            throw new RefetchException("チケットの件数が合いません（Redmine " + total + "件、取得済み "
                    + (merged.size() + snapshot.countOffset) + "件。削除・移動など）");
        }
        snapshot.issues = merged;
        snapshot.fetchTime = Duration.ofNanos(System.nanoTime() - start);
        logger.info("取得済みのチケット一覧を再利用し、" + since + " 以降に更新された " + changed.size() + "件を反映しました");
    }

    /**
     * 変更分の取得の起点（サーバーの時刻だけで決める）を返します。
     */
    private static Instant since(Snapshot snapshot, Map<String, Object> rootIssue) {
        Instant latest = instant(rootIssue, "updated_on");
        for (Map.Entry<Long, Map<String, Object>> entry : snapshot.issues.entrySet()) {
            Instant updated = instant(entry.getValue(), "updated_on");
            if (updated == null) {
                throw new RefetchException("チケット #" + entry.getKey() + " の更新日時がありません");
            }
            if (latest == null || updated.isAfter(latest)) {
                latest = updated;
            }
        }
        if (latest == null) {
            throw new RefetchException("更新日時がわかるチケットがありません");
        }
        return latest.minus(MARGIN).minus(snapshot.fetchTime).truncatedTo(ChronoUnit.SECONDS);
    }

    private static Instant instant(Map<String, Object> issue, String key) {
        Object value = issue == null ? null : issue.get(key);
        if (value == null) {
            return null;
        }
        try {
            return OffsetDateTime.parse(String.valueOf(value)).toInstant();
        } catch (DateTimeException e) {
            return null;
        }
    }
}
