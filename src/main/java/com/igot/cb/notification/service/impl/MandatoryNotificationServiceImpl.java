package com.igot.cb.notification.service.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.igot.cb.notification.enums.NotificationReadStatus;
import com.igot.cb.notification.enums.NotificationSubType;
import com.igot.cb.notification.service.MandatoryNotificationService;
import com.igot.cb.util.CbServerProperties;
import com.igot.cb.util.Constants;
import org.igot.common.ApiResponse;
import org.igot.common.auth.AccessTokenValidator;
import org.igot.common.cassandra.CassandraOperation;
import io.micrometer.common.util.StringUtils;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.*;

import static com.igot.cb.util.Constants.*;

@Service
@Slf4j
public class MandatoryNotificationServiceImpl implements MandatoryNotificationService {

    /**
     * Small columns read for ALL of a user's mandatory rows to filter, sort, count and page.
     * MESSAGE (the large JSON) is fetched afterwards only for the rows actually returned.
     */
    private static final List<String> STATUS_FIELDS = List.of(NOTIFICATION_ID, CREATED_AT, READ, IS_DELETED, SUB_TYPE);

    /** All display columns, fetched by primary key for the rows that are returned. */
    private static final List<String> FULL_FIELDS = List.of(NOTIFICATION_ID, CREATED_AT, TYPE, MESSAGE, READ, ROLE, SOURCE, CATEGORY, SUB_CATEGORY, SUB_TYPE, IS_DELETED);

    private final AccessTokenValidator accessTokenValidator;
    private final CassandraOperation cassandraOperation;
    private final ObjectMapper objectMapper;
    private final CbServerProperties cbServerProperties;

    public MandatoryNotificationServiceImpl(AccessTokenValidator accessTokenValidator,
                                            CassandraOperation cassandraOperation,
                                            ObjectMapper objectMapper,
                                            CbServerProperties cbServerProperties) {
        this.accessTokenValidator = accessTokenValidator;
        this.cassandraOperation = cassandraOperation;
        this.objectMapper = objectMapper;
        this.cbServerProperties = cbServerProperties;
    }

    /**
     * Retrieves a paginated list of mandatory notifications for the authenticated user.
     * Filters by date range, read status, and sub-type. Also computes sub-type statistics.
     *
     * @param token   auth token to identify the user
     * @param days    number of past days to include
     * @param page    zero-based page index
     * @param size    page size
     * @param status  read/unread/both filter
     * @param subType optional sub-type filter (e.g. ALERT, UPDATE)
     * @return ApiResponse containing paginated notifications and sub-type stats
     */
    @Override
    public ApiResponse getMandatoryNotificationsList(String token, int days, int page, int size, NotificationReadStatus status, String subType) {
        log.info("getMandatoryNotificationsList: started");
        ApiResponse response = ApiResponse.createDefaultResponse(Constants.USER_MANDATORY_NOTIFICATION_LIST);
        try {
            String userId = accessTokenValidator.fetchUserIdFromAccessToken(token);
            if (StringUtils.isEmpty(userId)) {
                log.warn("getMandatoryNotificationsList: Invalid or missing auth token");
                updateErrorDetails(response, Constants.USER_ID_DOESNT_EXIST, HttpStatus.BAD_REQUEST);
                return response;
            }
            if (page < 0 || size <= 0) {
                updateErrorDetails(response, INVALID_PAGE_OR_SIZE, HttpStatus.BAD_REQUEST);
                return response;
            }
            Instant fromDate = ZonedDateTime.now(ZoneOffset.UTC).minusDays(days).toInstant();
            List<Map<String, Object>> statusRows = fetchStatusRows(userId);
            List<Map<String, Object>> filtered = filterNotifications(statusRows, fromDate, status);
            List<Map<String, Object>> sorted = sortByCreatedAt(filtered);
            List<Map<String, Object>> subTypeStats = buildSubTypeStats(sorted);
            List<Map<String, Object>> bySubType = applySubTypeFilter(sorted, subType);
            response.setResponseCode(HttpStatus.OK);
            response.setResult(buildPaginatedResult(userId, bySubType, page, size, subTypeStats));
            log.info("getMandatoryNotificationsList: completed, count={}", bySubType.size());
        } catch (Exception e) {
            log.error("getMandatoryNotificationsList: Unexpected error - {}", e.getMessage(), e);
            updateErrorDetails(response, ERR_FETCHING_NOTIFICATION_LIST, HttpStatus.INTERNAL_SERVER_ERROR);
        }

        return response;
    }

    /**
     * Reads the small status columns of all the user's mandatory rows (up to
     * mandatory.notification.status.fetch.limit; the driver pages through them).
     * The table is clustered created_at ASC, so the old read with LIMIT 100 returned the
     * user's OLDEST 100 rows: once a user had more than 100, newer rows were never seen.
     */
    private List<Map<String, Object>> fetchStatusRows(String userId) {
        List<Map<String, Object>> rows = cassandraOperation.getRecordsByProperties(
                Constants.KEYSPACE_SUNBIRD, Constants.TABLE_MANDATORY_NOTIFICATION,
                Map.of(USER_ID, userId), STATUS_FIELDS, cbServerProperties.getMandatoryNotificationStatusFetchLimit());
        return rows == null ? Collections.emptyList() : rows;
    }

    /**
     * Loads all display columns for the given status rows in one query, by primary key
     * (user_id, created_at IN ...), and returns them in the same order. Rows that disappeared
     * between the two reads are skipped.
     */
    private List<Map<String, Object>> fetchFullRows(String userId, List<Map<String, Object>> statusRows) {
        List<Instant> createdAts = statusRows.stream()
                .map(r -> getInstant(r.get(CREATED_AT)))
                .filter(Objects::nonNull)
                .toList();
        if (createdAts.isEmpty()) {
            return Collections.emptyList();
        }
        Map<String, Object> key = new HashMap<>();
        key.put(USER_ID, userId);
        key.put(CREATED_AT, createdAts.size() == 1 ? createdAts.get(0) : new ArrayList<>(createdAts));
        List<Map<String, Object>> rows = cassandraOperation.getRecordsByProperties(
                Constants.KEYSPACE_SUNBIRD, Constants.TABLE_MANDATORY_NOTIFICATION,
                key, FULL_FIELDS, createdAts.size());
        if (CollectionUtils.isEmpty(rows)) {
            return Collections.emptyList();
        }
        Map<Instant, Map<String, Object>> byCreatedAt = new HashMap<>();
        for (Map<String, Object> row : rows) {
            Instant createdAt = getInstant(row.get(CREATED_AT));
            if (createdAt != null) {
                byCreatedAt.put(createdAt, row);
            }
        }
        return createdAts.stream().map(byCreatedAt::get).filter(Objects::nonNull).toList();
    }

    /**
     * Filters notifications by date range and read status, excluding deleted records.
     *
     * @param notifications raw notification list
     * @param fromDate      earliest allowed created_at instant
     * @param status        read status filter (READ, UNREAD, or BOTH)
     * @return filtered list of eligible notifications
     */
    private List<Map<String, Object>> filterNotifications(List<Map<String, Object>> notifications, Instant fromDate, NotificationReadStatus status) {
        return notifications.stream()
                .filter(n -> isNotificationEligible(n, fromDate, status))
                .toList();
    }

    /**
     * Checks whether a single notification passes the date, deletion, and read-status criteria.
     */
    private boolean isNotificationEligible(Map<String, Object> n, Instant fromDate, NotificationReadStatus status) {
        Instant createdAt = getInstant(n.get(CREATED_AT));
        if (createdAt == null || createdAt.isBefore(fromDate)) return false;
        if (Boolean.TRUE.equals(n.get(IS_DELETED))) return false;
        Boolean isRead = (Boolean) n.get(READ);
        if (status == NotificationReadStatus.READ && !Boolean.TRUE.equals(isRead)) return false;
        return status != NotificationReadStatus.UNREAD || Boolean.FALSE.equals(isRead);
    }

    /**
     * Sorts notifications by created_at in descending order (newest first), with nulls last.
     */
    private List<Map<String, Object>> sortByCreatedAt(List<Map<String, Object>> notifications) {
        return notifications.stream()
                .sorted(Comparator.comparing(
                        n -> getInstant(n.get(CREATED_AT)),
                        Comparator.nullsLast(Comparator.reverseOrder())
                ))
                .toList();
    }

    /**
     * Sorts notifications by created_at in ascending order (oldest first), with nulls last.
     */
    private List<Map<String, Object>> sortByCreatedAtAscending(List<Map<String, Object>> notifications) {
        return notifications.stream()
                .sorted(Comparator.comparing(
                        n -> getInstant(n.get(CREATED_AT)),
                        Comparator.nullsLast(Comparator.naturalOrder())
                ))
                .toList();
    }

    /**
     * Builds per-sub-type read/unread statistics from the provided notifications.
     * Results are ordered by the fixed {@link NotificationSubType} ordinal.
     *
     * @param notifications filtered and sorted notification list
     * @return list of maps, each containing name, read count, and unread count
     */
    private List<Map<String, Object>> buildSubTypeStats(List<Map<String, Object>> notifications) {
        return notifications.stream()
                .collect(java.util.stream.Collectors.groupingBy(
                        n -> (String) n.getOrDefault(SUB_TYPE, ALL),
                        java.util.stream.Collectors.teeing(
                                java.util.stream.Collectors.summingInt(n -> Boolean.TRUE.equals(n.get(READ)) ? 1 : 0),
                                java.util.stream.Collectors.summingInt(n -> Boolean.FALSE.equals(n.get(READ)) ? 1 : 0),
                                (readCount, unreadCount) -> Map.of(READ, (Object) readCount, UNREAD, (Object) unreadCount)
                        )
                ))
                .entrySet().stream()
                .map(e -> {
                    Map<String, Object> stat = new HashMap<>();
                    stat.put(NAME, e.getKey());
                    stat.putAll(e.getValue());
                    return stat;
                })
                .sorted(Comparator.comparingInt(stat -> getFixedOrderIndex((String) stat.get(NAME))))
                .toList();
    }

    /**
     * Filters notifications by sub-type. If subType is blank, all notifications are returned.
     */
    private List<Map<String, Object>> applySubTypeFilter(List<Map<String, Object>> notifications, String subType) {
        return notifications.stream()
                .filter(n -> StringUtils.isBlank(subType) || subType.equalsIgnoreCase((String) n.getOrDefault(SUB_TYPE, ALL)))
                .toList();
    }

    /**
     * Builds a paginated result map containing the current page of notifications,
     * pagination metadata, and sub-type statistics.
     *
     * @param notifications full list after filtering and sub-type selection
     * @param page          zero-based page index
     * @param size          page size
     * @param subTypeStats  pre-computed sub-type statistics
     * @return result map ready to set on the ApiResponse
     */
    private Map<String, Object> buildPaginatedResult(String userId, List<Map<String, Object>> notifications, int page, int size, List<Map<String, Object>> subTypeStats) {
        int total = notifications.size();
        int fromIndex = (int) Math.min((long) page * size, total);
        int toIndex = (int) Math.min((long) fromIndex + size, total);
        if (fromIndex > toIndex) fromIndex = toIndex;

        List<Map<String, Object>> processed = fetchFullRows(userId, notifications.subList(fromIndex, toIndex)).stream()
                .map(this::prepareNotificationResponse)
                .toList();

        Map<String, Object> resultMap = new HashMap<>();
        resultMap.put(NOTIFICATIONS, processed);
        resultMap.put(TOTAL_COUNT, total);
        resultMap.put(PAGE, page);
        resultMap.put(SIZE, size);
        resultMap.put(HAS_NEXT_PAGE, toIndex < total);
        resultMap.put(SUBTYPE_STATS, subTypeStats);
        return resultMap;
    }

    /**
     * Retrieves the oldest unread mandatory notification for the authenticated user.
     *
     * @param token auth token to identify the user
     * @return ApiResponse containing a single notification or an empty map if none exist
     */
    @Override
    public ApiResponse getCurrentMandatoryNotification(String token) {
        log.info("getCurrentMandatoryNotification: started");
        ApiResponse response = ApiResponse.createDefaultResponse(Constants.USER_MANDATORY_NOTIFICATION_CURRENT);
        try {
            String userId = accessTokenValidator.fetchUserIdFromAccessToken(token);
            if (StringUtils.isEmpty(userId)) {
                log.warn("getCurrentMandatoryNotification: Invalid or missing auth token");
                updateErrorDetails(response, Constants.USER_ID_DOESNT_EXIST, HttpStatus.BAD_REQUEST);
                return response;
            }
            // Status columns of all rows first (no MESSAGE); most users have nothing unread.
            List<Map<String, Object>> filtered = filterNotifications(fetchStatusRows(userId), Instant.MIN, NotificationReadStatus.UNREAD);
            List<Map<String, Object>> sorted = sortByCreatedAtAscending(filtered);
            Map<String, Object> current = null;
            if (!sorted.isEmpty()) {
                // Full row of the oldest unread one, re-checked in case it was read in between.
                List<Map<String, Object>> full = fetchFullRows(userId, List.of(sorted.get(0)));
                if (!full.isEmpty() && isNotificationEligible(full.get(0), Instant.MIN, NotificationReadStatus.UNREAD)) {
                    current = full.get(0);
                }
            }
            if (current == null) {
                response.setResponseCode(HttpStatus.OK);
                response.setResult(Map.of(NOTIFICATION, Collections.emptyMap()));
                log.info("getCurrentMandatoryNotification: completed, no notifications found");
                return response;
            }
            Map<String, Object> notification = prepareNotificationResponse(current);
            response.setResponseCode(HttpStatus.OK);
            response.setResult(Map.of(NOTIFICATION, notification));
            log.info("getCurrentMandatoryNotification: completed");
        } catch (Exception e) {
            log.error("getCurrentMandatoryNotification: Unexpected error - {}", e.getMessage(), e);
            updateErrorDetails(response, ERR_FETCHING_NOTIFICATION, HttpStatus.INTERNAL_SERVER_ERROR);
        }
        return response;
    }

    /**
     * Marks a single mandatory notification as read using the composite key (user_id, created_at).
     * The request body must contain both 'id' and 'createdAt' fields.
     *
     * @param token       auth token to identify the user
     * @param requestBody request map containing 'request' with 'id' and 'createdAt'
     * @return ApiResponse indicating success or failure
     */
    @Override
    public ApiResponse markMandatoryNotificationsAsRead(String token, Map<String, Object> requestBody) {
        log.info("markMandatoryNotificationsAsRead: started");
        Map<String, Object> request = (Map<String, Object>) requestBody.get(Constants.REQUEST);
        ApiResponse response = ApiResponse.createDefaultResponse(Constants.USER_MANDATORY_NOTIFICATION_READ);
        String userId = accessTokenValidator.fetchUserIdFromAccessToken(token);
        if (StringUtils.isEmpty(userId)) {
            log.warn("markMandatoryNotificationsAsRead: Invalid or missing auth token");
            updateErrorDetails(response, Constants.USER_ID_DOESNT_EXIST, HttpStatus.BAD_REQUEST);
            return response;
        }
        String notificationId = (String) request.get(ID);
        String createdAtStr = (String) request.get(CREATED_AT);
        if (StringUtils.isBlank(notificationId) || StringUtils.isBlank(createdAtStr)) {
            log.warn("markMandatoryNotificationsAsRead: Missing required fields - id={}, createdAt={}", notificationId, createdAtStr);
            updateErrorDetails(response, ERR_ID_AND_CREATED_AT_REQUIRED, HttpStatus.BAD_REQUEST);
            return response;
        }
        try {
            Instant createdAt = getInstant(createdAtStr);
            if (createdAt == null) {
                log.warn("markMandatoryNotificationsAsRead: Invalid createdAt format - {}", createdAtStr);
                updateErrorDetails(response, ERR_INVALID_CREATED_AT_FORMAT, HttpStatus.BAD_REQUEST);
                return response;
            }
            Map<String, Object> compositeKey = Map.of(USER_ID, userId, CREATED_AT, createdAt);
            List<Map<String, Object>> existing = cassandraOperation.getRecordsByProperties(
                    Constants.KEYSPACE_SUNBIRD, Constants.TABLE_MANDATORY_NOTIFICATION,
                    compositeKey, Collections.singletonList(NOTIFICATION_ID), 1
            );
            if (CollectionUtils.isEmpty(existing)) {
                log.warn("markMandatoryNotificationsAsRead: Notification not found for userId={}, createdAt={}", userId, createdAt);
                updateErrorDetails(response, ERR_NOTIFICATION_NOT_FOUND, HttpStatus.NOT_FOUND);
                return response;
            }
            Instant now = Instant.now();
            Map<String, Object> result = cassandraOperation.updateRecord(
                    Constants.KEYSPACE_SUNBIRD, Constants.TABLE_MANDATORY_NOTIFICATION,
                    Map.of(READ, true, READ_AT, now),
                    compositeKey
            );
            if (Constants.SUCCESS.equalsIgnoreCase((String) result.get(Constants.RESPONSE))) {
                response.getParams().setStatus(Constants.SUCCESS);
                response.getParams().setErrMsg(MSG_NOTIFICATION_MARKED_READ);
                response.setResponseCode(HttpStatus.OK);
                response.setResult(Map.of(ID, notificationId, READ, true, READ_AT, now.toString()));
                log.info("markMandatoryNotificationsAsRead: completed");
                decrementUnreadCount(Constants.KEYSPACE_SUNBIRD, Constants.TABLE_UNREAD_NOTIFICATION_COUNT, userId);
            } else {
                log.error("markMandatoryNotificationsAsRead: Cassandra update failed for notificationId={}, userId={}", notificationId, userId);
                updateErrorDetails(response, ERR_FAILED_TO_UPDATE_NOTIFICATION, HttpStatus.INTERNAL_SERVER_ERROR);
            }
        } catch (Exception e) {
            log.error("markMandatoryNotificationsAsRead: Unexpected error - {}", e.getMessage(), e);
            updateErrorDetails(response, ERR_UPDATING_NOTIFICATION, HttpStatus.INTERNAL_SERVER_ERROR);
        }

        return response;
    }

    /**
     * Transforms a raw DB record into a client-facing notification map.
     * Removes internal fields (is_deleted, updated_at, user_id, read_at, template_id),
     * parses the message field from JSON string to JsonNode, and formats created_at as ISO string.
     */
    private Map<String, Object> prepareNotificationResponse(Map<String, Object> dbRecord) {
        Map<String, Object> resultMap = new HashMap<>(dbRecord);
        List.of(Constants.IS_DELETED, Constants.UPDATED_AT, Constants.USER_ID, Constants.READ_AT, Constants.TEMPLATE_ID)
                .forEach(resultMap::remove);
        Object messageObj = resultMap.get(Constants.MESSAGE);
        if (messageObj instanceof String strMessage) {
            try {
                JsonNode parsed = objectMapper.readTree(strMessage);
                resultMap.put(Constants.MESSAGE, parsed);
            } catch (Exception e) {
                log.warn("prepareNotificationResponse: Failed to parse message as JSON - {}", e.getMessage());
            }
        }
        Object createdAtObj = resultMap.get(Constants.CREATED_AT);
        if (createdAtObj instanceof Instant instant) {
            resultMap.put(Constants.CREATED_AT, instant.toString());
        }
        return resultMap;
    }

    /**
     * Returns the fixed display order index for a given sub-type based on {@link NotificationSubType} ordinal.
     * Unknown sub-types are placed at the end.
     */
    private int getFixedOrderIndex(String subType) {
        try {
            if (subType != null) {
                return NotificationSubType.valueOf(subType.toUpperCase()).ordinal();
            }
        } catch (IllegalArgumentException e) {
            return Integer.MAX_VALUE;
        }
        return 0;
    }

    /**
     * Converts various possible date representations (Instant, Date, ISO-8601 String) to an Instant.
     *
     * @param value the raw value from the database or request
     * @return parsed Instant, or null if the value is unrecognized or unparseable
     */
    private Instant getInstant(Object value) {
        if (value instanceof Instant instant) {
            return instant;
        } else if (value instanceof Date date) {
            return date.toInstant();
        } else if (value instanceof String str) {
            try {
                return Instant.parse(str);
            } catch (Exception e) {
                log.warn("getInstant: Unparseable value - {}", value);
            }
        }
        return null;
    }

    /**
     * Sets error status, message, and HTTP status code on the given ApiResponse.
     */
    private void updateErrorDetails(ApiResponse response, String errorMessage, HttpStatus httpStatus) {
        response.getParams().setStatus(Constants.FAILED);
        response.getParams().setErrMsg(errorMessage);
        response.setResponseCode(httpStatus);
    }

    /**
     * Decrements the unread notification count for the given user by 1.
     * Count is never decremented below 0. If no record exists, the call is a no-op.
     */
    private void decrementUnreadCount(String keyspace, String table, String userId) {
        try {
            Map<String, Object> criteria = Map.of(USER_ID, userId);
            List<String> fields = Collections.singletonList(COUNT);
            List<Map<String, Object>> records = cassandraOperation.getRecordsByProperties(
                    keyspace, table, criteria, fields, 1
            );
            if (CollectionUtils.isEmpty(records)) {
                log.warn("decrementUnreadCount: No count record found for user {} — skipping", userId);
                return;
            }
            Map<String, Object> countRecord = records.get(0);
            if (countRecord == null || countRecord.get(COUNT) == null) {
                log.warn("decrementUnreadCount: No count record found for user {} — skipping", userId);
                return;
            }
            int currentCount = (int) countRecord.get(COUNT);
            if (currentCount <= 0) {
                log.warn("decrementUnreadCount: Count is already 0 for user {} — skipping", userId);
                return;
            }
            Map<String, Object> updates = new HashMap<>();
            updates.put(COUNT, currentCount - 1);
            updates.put(UPDATED_AT, Instant.now());
            cassandraOperation.updateRecord(keyspace, table, updates, criteria);
        } catch (Exception e) {
            log.error("decrementUnreadCount: Failed for user={} error={}", userId, e.getMessage(), e);
        }
    }
}
