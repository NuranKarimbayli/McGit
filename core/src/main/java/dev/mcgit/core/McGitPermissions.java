package dev.mcgit.core;

/**
 * Canonical {@code mcgit.*} permission node names shared by all adapters.
 * Each adapter maps its platform's permission check onto these constants;
 * {@code mcgit.admin} is the wildcard that satisfies every node.
 *
 * <p>Node → command mapping:
 * <ul>
 *   <li>{@code mcgit.backup} — {@code /mcgit backup}</li>
 *   <li>{@code mcgit.status} — {@code /mcgit status|log|last}</li>
 *   <li>{@code mcgit.diff} — {@code /mcgit diff}</li>
 *   <li>{@code mcgit.ignores} — {@code /mcgit ignores}</li>
 *   <li>{@code mcgit.tag} — {@code /mcgit tag}</li>
 *   <li>{@code mcgit.restore} — {@code /mcgit restore}</li>
 *   <li>{@code mcgit.reload} — {@code /mcgit reload}</li>
 *   <li>{@code mcgit.lang} — {@code /mcgit lang}</li>
 *   <li>{@code mcgit.network} — {@code /mcgit network}</li>
 *   <li>{@code mcgit.update.notify} — receive update notifications in chat</li>
 *   <li>{@code mcgit.use} — base gate for the {@code /mcgit} command itself</li>
 *   <li>{@code mcgit.admin} — implies every node above</li>
 * </ul>
 */
public final class McGitPermissions {

    public static final String USE = "mcgit.use";
    public static final String ADMIN = "mcgit.admin";
    public static final String BACKUP = "mcgit.backup";
    public static final String STATUS = "mcgit.status";
    public static final String DIFF = "mcgit.diff";
    public static final String IGNORES = "mcgit.ignores";
    public static final String TAG = "mcgit.tag";
    public static final String RESTORE = "mcgit.restore";
    public static final String RELOAD = "mcgit.reload";
    public static final String UPDATE_NOTIFY = "mcgit.update.notify";
    public static final String DOCTOR = "mcgit.doctor";
    public static final String DASHBOARD = "mcgit.dashboard";
    public static final String NETWORK = "mcgit.network";
    public static final String LANG = "mcgit.lang";

    private McGitPermissions() {
    }

    /**
     * The node required for a {@code /mcgit} subcommand.
     *
     * @return the node, or {@code null} when any {@code mcgit.use} holder may run it
     */
    public static String requiredNode(String subcommand) {
        return switch (subcommand) {
            case "backup", "commit" -> BACKUP;
            case "status", "log", "last" -> STATUS;
            case "diff" -> DIFF;
            case "ignores" -> IGNORES;
            case "tag" -> TAG;
            case "restore" -> RESTORE;
            case "reload" -> RELOAD;
            case "doctor" -> DOCTOR;
            case "dashboard" -> DASHBOARD;
            case "network" -> NETWORK;
            case "lang" -> LANG;
            default -> null; // help and unknown subcommands need only mcgit.use
        };
    }
}
