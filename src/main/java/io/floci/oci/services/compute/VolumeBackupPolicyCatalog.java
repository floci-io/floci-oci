package io.floci.oci.services.compute;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Oracle's predefined volume backup policies, as ListVolumeBackupPolicies returned them on real OCI
 * (realm oc1, December 2026): their OCIDs, order, schedules and creation times. In another realm the
 * OCID differs only in its realm (inferred).
 */
final class VolumeBackupPolicyCatalog {

    /** One schedule of a predefined policy. */
    record Schedule(String period, long retentionSeconds) {

        Map<String, Object> toWire() {
            Map<String, Object> json = new LinkedHashMap<>();
            json.put("backupType", "INCREMENTAL");
            json.put("offsetSeconds", 0);
            json.put("period", period);
            json.put("retentionSeconds", retentionSeconds);
            json.put("timeZone", "REGIONAL_DATA_CENTER_TIME");
            return json;
        }
    }

    /** A predefined policy; {@code uniqueId} is the last part of its OCID. */
    record Policy(String displayName, String uniqueId, String timeCreated, List<Schedule> schedules) {

        String id(String realm) {
            return "ocid1.volumebackuppolicy." + realm + ".." + uniqueId;
        }

        Map<String, Object> toWire(String realm) {
            List<Map<String, Object>> scheduleWires = new ArrayList<>();
            for (Schedule schedule : schedules) {
                scheduleWires.add(schedule.toWire());
            }
            Map<String, Object> json = new LinkedHashMap<>();
            json.put("id", id(realm));
            json.put("displayName", displayName);
            json.put("schedules", scheduleWires);
            json.put("definedTags", Map.of());
            json.put("freeformTags", Map.of());
            json.put("timeCreated", timeCreated);
            return json;
        }
    }

    private static final Schedule DAILY = new Schedule("ONE_DAY", 604_800);
    private static final Schedule WEEKLY = new Schedule("ONE_WEEK", 2_419_200);
    private static final Schedule MONTHLY = new Schedule("ONE_MONTH", 31_557_600);
    private static final Schedule YEARLY = new Schedule("ONE_YEAR", 157_680_000);

    static final List<Policy> POLICIES = List.of(
            new Policy("silver", "aaaaaaaa7hwv7iscewqqcmyqe2zuzfce6setvckhbxduswtxf6ctew7e54ja",
                    "2017-10-01T00:00:00.001Z", List.of(WEEKLY, MONTHLY, YEARLY)),
            new Policy("bronze", "aaaaaaaadrzfwjb5tflixtmy5axp2kx65uqakgnupfogabzjhtn5x5dfra6q",
                    "2017-10-01T00:00:00.000Z", List.of(MONTHLY, YEARLY)),
            new Policy("gold", "aaaaaaaagcremuefit7dpcnjpdrtphjk4bwm3emm55t6cghctt2m6iyyjdva",
                    "2017-10-01T00:00:00.002Z", List.of(DAILY, WEEKLY, MONTHLY, YEARLY)));

    private VolumeBackupPolicyCatalog() {
    }

    static Optional<Policy> policy(String id, String realm) {
        return POLICIES.stream().filter(policy -> policy.id(realm).equals(id)).findFirst();
    }
}
