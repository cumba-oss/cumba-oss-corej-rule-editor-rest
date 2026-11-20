package net.cumba.corej.editor.git;

/**
 * What a reader looks at in the {@link SharedStore}: a branch or a tag of the bound repository, by
 * its short name. A tag is reviewable like a branch and never writable.
 *
 * @param kind
 *            branch or tag
 * @param name
 *            the short name ({@code main}, {@code v1.2}), without {@code refs/heads/} or
 *            {@code refs/tags/}
 */
public record RefKey(Kind kind, String name)
{

    /** The two kinds of ref a reader can view. */
    public enum Kind
    {
        /** {@code refs/heads/<name>}. */
        BRANCH,
        /** {@code refs/tags/<name>}, peeled to its commit. */
        TAG
    }

    /** The key of the branch {@code aName}. */
    public static RefKey branch(String aName)
    {
        return new RefKey(Kind.BRANCH, aName);
    }


    /** The key of the tag {@code aName}. */
    public static RefKey tag(String aName)
    {
        return new RefKey(Kind.TAG, aName);
    }
}
