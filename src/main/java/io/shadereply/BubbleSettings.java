package io.shadereply;

import java.util.Locale;

/**
 * Per-app system bubble preference. Android stores it per package in
 * notification_policy.xml, so both read and write take a package name: WeChat and QQ are two
 * independent records.
 */
final class BubbleSettings {
    private static final String READ = """
            policy=/data/system/notification_policy.xml
            [ -r "$policy" ] || exit 1
            preference=$(abx2xml "$policy" - | awk -v uid=%d -v pkg=%s '
                BEGIN { q = sprintf("%%c", 34) }
                /<package[[:space:]]/ && index($0, "name=" q pkg q) && index($0, "uid=" q uid q) {
                    if (index($0, "allow_bubble=" q "1" q)) print 1
                    else if (index($0, "allow_bubble=" q "2" q)) print 2
                    else print 0
                    exit
                }
            ')
            echo "${preference:-0}"
            """;

    private BubbleSettings() {}

    static int read(String packageName, int uid) {
        if (packageName == null || packageName.isEmpty() || uid < 0) return -1;
        var result = RootCommand.run(String.format(Locale.ROOT, READ, uid, packageName));
        if (!result.succeeded()) return -1;
        return switch (result.output()) {
            case "0" -> 0;
            case "1" -> 1;
            case "2" -> 2;
            default -> -1;
        };
    }

    static boolean apply(String packageName, int userId, int preference) {
        if (packageName == null || packageName.isEmpty()) return false;
        if (userId < 0 || preference < 0 || preference > 2) return false;
        return RootCommand.run("cmd notification set_bubbles " + packageName + " " +
                preference + " " + userId).succeeded();
    }
}
