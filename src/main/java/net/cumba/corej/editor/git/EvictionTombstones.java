package net.cumba.corej.editor.git;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import net.cumba.corej.editor.config.EditorProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * What the server leaves behind when it removes a user's workspace
 * (PLAN-bugfix-rule-editor-no-storage-for-readonly 3.4, RV-RENR-CL M4; RO-Q5 (c)): one small file
 * {@code <workspace-root>/.evicted/<user id>} naming the branch the workspace was on, when and why
 * it went, and — when the 7-day retention deleted work that was never on the forge — which work is
 * lost. Sessions are not persisted, so this marker is what outlives them: the user's next login
 * continues on that branch and is told, and a write stamped for another branch is refused
 * ({@code 409 WORKSPACE_EVICTED}) instead of silently landing elsewhere.
 *
 * <p>
 * Written BEFORE the directory is deleted; cleared when a workspace is created again or the user
 * dismisses the notice. A marker that cannot be read is treated as absent and logged — it must
 * never lock a user out.
 * </p>
 */
@Component
public final class EvictionTombstones
{

    static final String DIR = ".evicted";

    private static final System.Logger LOG = System.getLogger(EvictionTombstones.class.getName());

    private static final JsonMapper JSON = JsonMapper.builder().build();

    /**
     * What a tombstone says.
     *
     * @param branch
     *            the branch the workspace was on
     * @param head
     *            its commit then
     * @param at
     *            when the workspace was removed
     * @param reason
     *            why, in words for the user
     * @param lostBranches
     *            the branches whose unpushed commits were deleted with it; empty when none were
     * @param lostUncommitted
     *            how many uncommitted files were deleted with it
     */
    public record Tombstone(String branch, String head, Instant at, String reason,
            List<String> lostBranches, int lostUncommitted)
    {

        public Tombstone
        {
            lostBranches = List.copyOf(lostBranches);
        }


        /** Whether the removal deleted work that was never on the forge. */
        public boolean lostWork()
        {
            return !lostBranches.isEmpty() || lostUncommitted > 0;
        }
    }

    private final Path dir;

    /** The tombstones under {@code editor.workspace-root}. */
    @Autowired
    public EvictionTombstones(EditorProperties aProperties)
    {
        this(aProperties.workspaceRootPath().resolve(DIR));
    }


    EvictionTombstones(Path aDir)
    {
        dir = aDir;
    }


    private Path file(long aUserId)
    {
        return dir.resolve(Long.toString(aUserId));
    }


    /**
     * Writes the user's tombstone, replacing an older one, atomically: a reader sees the old one,
     * the new one or none, never half of one.
     */
    public void record(long aUserId, Tombstone aTombstone) throws IOException
    {
        ObjectNode node = JSON.createObjectNode();
        node.put("branch", aTombstone.branch());
        node.put("head", aTombstone.head());
        node.put("at", aTombstone.at().toString());
        node.put("reason", aTombstone.reason());
        ArrayNode lost = node.putArray("lostBranches");
        aTombstone.lostBranches().forEach(lost::add);
        node.put("lostUncommitted", aTombstone.lostUncommitted());
        Files.createDirectories(dir);
        Path target = file(aUserId);
        Path tmp = dir.resolve(aUserId + ".tmp");
        Files.writeString(tmp, JSON.writeValueAsString(node), StandardCharsets.UTF_8);
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE);
    }


    /** The user's tombstone, when one exists and can be read. */
    public Optional<Tombstone> read(long aUserId)
    {
        Path f = file(aUserId);
        if (!Files.isRegularFile(f))
        {
            return Optional.empty();
        }
        try
        {
            JsonNode node = JSON.readTree(Files.readString(f, StandardCharsets.UTF_8));
            List<String> lost = new java.util.ArrayList<>();
            node.path("lostBranches").forEach(b -> lost.add(b.asString()));
            return Optional.of(new Tombstone(node.path("branch").asString(),
                    node.path("head").asString(), Instant.parse(node.path("at").asString()),
                    node.path("reason").asString(), lost, node.path("lostUncommitted").asInt()));
        }
        catch (IOException | RuntimeException e)
        {
            LOG.log(System.Logger.Level.WARNING,
                    "the workspace tombstone of user " + aUserId + " cannot be read; ignored", e);
            return Optional.empty();
        }
    }


    /** Removes the user's tombstone; a no-op without one. */
    public void dismiss(long aUserId) throws IOException
    {
        Files.deleteIfExists(file(aUserId));
    }
}
