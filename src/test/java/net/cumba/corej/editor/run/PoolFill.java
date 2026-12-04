package net.cumba.corej.editor.run;

/**
 * A run pool filled for a test: every free worker slot taken and every queue place taken, so the
 * next request for a slot is {@code 503 RUN_BUSY} at once; closing gives both back. For tests of
 * other packages (the web layer), which cannot reach the package-private pool.
 */
public final class PoolFill implements AutoCloseable
{

    private final RunService.Pool pool;

    private final int slots;

    private int places;

    private PoolFill(RunService.Pool aPool)
    {
        pool = aPool;
        slots = aPool.takeAll();
        while (aPool.enterQueue())
        {
            places++;
        }
    }


    /**
     * Fills the signed-in ({@code false}) or the anonymous ({@code true}) pool of a run service.
     *
     * @param aRuns
     *            the service
     * @param anAnonymous
     *            which pool
     * @return the fill, to close
     */
    public static PoolFill fill(RunService aRuns, boolean anAnonymous)
    {
        return new PoolFill(aRuns.pool(anAnonymous));
    }


    @Override
    public void close()
    {
        for (int i = 0; i < places; i++)
        {
            pool.leaveQueue();
        }
        places = 0;
        pool.giveBack(slots);
    }
}
