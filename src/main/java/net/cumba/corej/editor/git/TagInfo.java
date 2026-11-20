package net.cumba.corej.editor.git;

/**
 * One tag in the picker: reviewable like a branch, never writable.
 *
 * @param name
 *            the short name
 * @param head
 *            the commit the tag peels to — never an annotated tag's own object id
 * @param current
 *            the session is looking at this tag
 */
public record TagInfo(String name, String head, boolean current)
{
}
