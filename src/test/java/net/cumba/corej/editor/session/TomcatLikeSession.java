package net.cumba.corej.editor.session;

import jakarta.servlet.ServletContext;
import jakarta.servlet.http.HttpSession;
import jakarta.servlet.http.HttpSessionBindingEvent;
import jakarta.servlet.http.HttpSessionBindingListener;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A session that behaves as Tomcat 11's {@code StandardSession} does where the session limits care
 * (PLAN-feature-rule-editor-session-limits, RV-Q42-Q43 H1 / M3; read in the 11.0.24 bytecode):
 * <ul>
 * <li>{@link #setAttribute} binds the new value BEFORE it unbinds the replaced one;</li>
 * <li>{@link #invalidate} holds the session's own monitor while it unbinds every attribute, as
 * {@code StandardSession.expire} does, and refuses an ended session;</li>
 * <li>{@link #getLastAccessedTime()} throws once the session is invalid and takes no monitor;
 * {@link #getId()} takes none either.</li>
 * </ul>
 * The last access is set by the test; {@link #lastAccessHook} runs inside
 * {@link #getLastAccessedTime()} so a test can stop a thread there — inside the registry's lock.
 */
class TomcatLikeSession implements HttpSession
{

    private static final AtomicInteger IDS = new AtomicInteger();

    private final Map<String, Object> attributes = new ConcurrentHashMap<>();

    private volatile String id = "s" + IDS.incrementAndGet();

    private volatile boolean valid = true;

    private volatile long lastAccessedTime;

    private volatile int maxInactiveInterval;

    /**
     * Runs inside {@link #setAttribute} after the new value is bound and before it is stored —
     * where Tomcat's {@code expire()} can take its snapshot of the attributes and miss it.
     */
    volatile Runnable afterBindHook = () ->
    {
    };

    /** Runs inside {@link #getLastAccessedTime()} before it answers. */
    volatile Runnable lastAccessHook = () ->
    {
    };

    TomcatLikeSession(long aLastAccessedTime)
    {
        lastAccessedTime = aLastAccessedTime;
    }


    void accessedAt(long aMillis)
    {
        lastAccessedTime = aMillis;
    }


    /** {@code HttpServletRequest.changeSessionId()}: the same session under a new id. */
    void changeId()
    {
        id = "s" + IDS.incrementAndGet();
    }


    boolean isValid()
    {
        return valid;
    }


    @Override
    public long getCreationTime()
    {
        return 0;
    }


    @Override
    public String getId()
    {
        return id;
    }


    @Override
    public long getLastAccessedTime()
    {
        if (!valid)
        {
            throw new IllegalStateException("getLastAccessedTime: Session already invalidated");
        }
        lastAccessHook.run();
        return lastAccessedTime;
    }


    @Override
    public ServletContext getServletContext()
    {
        return null;
    }


    @Override
    public void setMaxInactiveInterval(int aInterval)
    {
        maxInactiveInterval = aInterval;
    }


    @Override
    public int getMaxInactiveInterval()
    {
        return maxInactiveInterval;
    }


    @Override
    public Object getAttribute(String aName)
    {
        if (!valid)
        {
            throw new IllegalStateException("getAttribute: Session already invalidated");
        }
        return attributes.get(aName);
    }


    @Override
    public Enumeration<String> getAttributeNames()
    {
        return Collections.enumeration(List.copyOf(attributes.keySet()));
    }


    @Override
    public void setAttribute(String aName, Object aValue)
    {
        if (!valid)
        {
            throw new IllegalStateException("setAttribute: Session already invalidated");
        }
        if (aValue instanceof HttpSessionBindingListener l)
        {
            l.valueBound(new HttpSessionBindingEvent(this, aName, aValue));
        }
        afterBindHook.run();
        Object old = attributes.put(aName, aValue);
        if (old != aValue && old instanceof HttpSessionBindingListener l)
        {
            l.valueUnbound(new HttpSessionBindingEvent(this, aName, old));
        }
    }


    @Override
    public void removeAttribute(String aName)
    {
        Object old = attributes.remove(aName);
        if (old instanceof HttpSessionBindingListener l)
        {
            l.valueUnbound(new HttpSessionBindingEvent(this, aName, old));
        }
    }


    @Override
    public void invalidate()
    {
        synchronized (this)
        {
            if (!valid)
            {
                throw new IllegalStateException("invalidate: Session already invalidated");
            }
            valid = false;
            for (String name : List.copyOf(attributes.keySet()))
            {
                removeAttribute(name);
            }
        }
    }


    @Override
    public boolean isNew()
    {
        return false;
    }
}
