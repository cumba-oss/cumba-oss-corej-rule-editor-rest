package net.cumba.corej.editor.git;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import org.eclipse.jgit.lib.ObjectId;

/**
 * What the {@link SharedStore} held after a fetch, immutable: a request reads the store's current
 * state ONCE and resolves everything from that one object, so a fetch completing meanwhile cannot
 * tear it (PLAN-bugfix-rule-editor-no-storage-for-readonly 3.2).
 *
 * @param heads
 *            branch name → commit
 * @param tags
 *            tag name → the commit the tag PEELS to (an annotated tag's own object id is never
 *            handed out; a tag of something that is not a commit is left out)
 * @param seq
 *            counts the fetches that changed a ref, from 1: it moves with new content, never with
 *            fetch churn
 * @param fetchedAt
 *            when the last successful fetch completed, whether or not it changed a ref
 */
public record StoreState(Map<String, ObjectId> heads, Map<String, ObjectId> tags, long seq,
        Instant fetchedAt)
{

    public StoreState
    {
        heads = Map.copyOf(heads);
        tags = Map.copyOf(tags);
    }


    /** The commit a branch or tag names in this state; empty when the state lacks the ref. */
    public Optional<ObjectId> ref(RefKey aKey)
    {
        return Optional
                .ofNullable((aKey.kind() == RefKey.Kind.TAG ? tags : heads).get(aKey.name()));
    }


    /** Whether a fetch that completed later found the same refs. */
    boolean sameRefs(Map<String, ObjectId> aHeads, Map<String, ObjectId> aTags)
    {
        return heads.equals(aHeads) && tags.equals(aTags);
    }


    /** This state with a newer freshness time: the content, and so {@code seq}, are unchanged. */
    StoreState refreshedAt(Instant aNow)
    {
        return new StoreState(heads, tags, seq, aNow);
    }
}
