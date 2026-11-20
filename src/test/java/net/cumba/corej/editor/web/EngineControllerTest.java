package net.cumba.corej.editor.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import net.cumba.corej.editor.config.EditorProperties;
import net.cumba.corej.editor.corpus.CorpusAnalysisIndex;
import net.cumba.corej.editor.corpus.CorpusLayout;
import net.cumba.corej.editor.engine.CdtService;
import net.cumba.corej.editor.engine.DirectiveCatalogue;
import net.cumba.corej.editor.engine.EngineStore;
import net.cumba.corej.editor.engine.PackageStandards;
import net.cumba.corej.editor.engine.RuleAnalyser;
import net.cumba.corej.editor.error.EditorException;
import net.cumba.corej.editor.git.WorkspaceService;
import net.cumba.corej.editor.run.RunService;
import net.cumba.corej.editor.session.AccessMode;
import net.cumba.corej.editor.session.SessionUser;
import net.cumba.corej.editor.testing.FakeForge;
import net.cumba.corej.editor.testing.RemoteRepo;
import net.cumba.corej.editor.testing.Stores;
import net.cumba.corej.editor.testing.TestStore;
import net.cumba.corej.editor.web.dto.Dtos;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpSession;

/**
 * The engine endpoints without the MVC stack: which packages a C-code lookup answers, and each
 * endpoint's own checks in their order (the security chain applies the reader gate earlier, so only
 * a direct call shows the endpoint's own statement of it).
 */
class EngineControllerTest
{

    @TempDir
    Path tmp;

    @Test
    void codelistLookupsAnswerTheNewestPackagesByDateAcrossStandards() throws IOException
    {
        // RS7: package ids were sorted as plain descending strings, so every sendct-* came before
        // every sdtmct-* and adamct-* whatever its date, and the stop-at-three cut-off could
        // answer one standard's packages only
        Path file = tmp.resolve("store.zip");
        TestStore.writeWithCtPackages(file, List.of("sdtmct-2023-12-15", "sdtmct-2025-03-28",
                "sendct-2024-09-27", "adamct-2025-06-27"));
        try (EngineStore store = new EngineStore(file))
        {
            Dtos.CodelistLookup answer = EngineController.lookup(store.store().orElseThrow(),
                    " " + TestStore.SEX_CODELIST + " ", null);
            assertEquals(TestStore.SEX_CODELIST, answer.query());
            assertEquals(List.of("adamct-2025-06-27", "sdtmct-2025-03-28", "sendct-2024-09-27"),
                    answer.hits().stream().map(Dtos.CodelistHit::ctPackage).toList(),
                    "newest by date first, three or more hits, then stop");
        }
    }


    @Test
    void packagesOrderByTheirDateNewestFirstThenByIdAndUndatedOnesLast()
    {
        assertEquals(
                List.of("adamct-2025-06-27", "sendct-2025-06-27", "sdtmct-2025-03-28",
                        "sdtmct-2024-09-27", "aaa-custom", "zzz-custom"),
                EngineController
                        .newestFirst(List.of("sdtmct-2024-09-27", "aaa-custom", "sendct-2025-06-27",
                                "zzz-custom", "sdtmct-2025-03-28", "adamct-2025-06-27")));
        assertTrue(EngineController.newestFirst(List.of()).isEmpty());
    }

    // ---- the endpoints' own checks, in their order, without the security chain --------------

    static final int MAX = 100;

    /** A controller over real collaborators that never clone: no request here reaches a corpus. */
    final class Fixture implements AutoCloseable
    {

        final EngineStore store = new EngineStore((Path) null);

        final PackageStandards standards;

        final RunService runs;

        final ClientAddress clients;

        final EngineController controller;

        /**
         * Never fetched in these tests (nothing to release), closed with the fixture all the same.
         */
        private final Stores stores;

        Fixture() throws IOException
        {
            EditorProperties props = new EditorProperties();
            props.getRepository().setUrl("https://forge.example.test/acme/rules.git");
            props.setWorkspaceRoot(tmp.resolve("workspaces").toString());
            props.getLimits().setMaxBufferBytes(MAX);
            standards = new PackageStandards();
            stores = Stores.of(props);
            WorkspaceService workspaces = stores.workspaces(props);
            runs = new RunService(props, store, standards, workspaces);
            clients = new ClientAddress(props);
            // anonymous reads are off: an AnonymousClone that is never started serves nothing
            Access access = stores.access(props, workspaces, new FakeForge());
            controller = new EngineController(access, new RuleAnalyser(store, standards),
                    new CorpusAnalysisIndex(store, standards), store, runs, props, clients);
        }


        @Override
        public void close() throws IOException
        {
            standards.close();
            store.close();
            stores.close();
        }
    }

    private static final SessionUser USER = new SessionUser(8, "mw", "Michael", "mw@x.test",
            AccessMode.EDIT, "main");

    private static final String BIG = "#".repeat(MAX + 1);

    private static final String SMALL = "#";

    private static MockHttpServletRequest request()
    {
        return new MockHttpServletRequest("POST", "/api/x");
    }


    private static String assertRefused(String aCode, Executable aCall)
    {
        EditorException e = assertThrows(EditorException.class, aCall);
        assertEquals(aCode, e.code(), e.getMessage());
        return e.getMessage();
    }


    @Test
    void anAnalysisChecksItsBuffersBeforeItLooksForAReader() throws IOException
    {
        try (Fixture f = new Fixture())
        {
            assertTrue(assertRefused(EngineController.TOO_LARGE,
                    () -> f.controller.analyse(null,
                            new Dtos.Analyse(RemoteRepo.CHECK_A, BIG, null), request()))
                                    .startsWith("content is " + (MAX + 1) + " bytes"));
            assertTrue(assertRefused(EngineController.TOO_LARGE,
                    () -> f.controller.analyse(null,
                            new Dtos.Analyse(RemoteRepo.CHECK_A, SMALL, BIG), request()))
                                    .startsWith("docs is"));
            assertRefused("UNAUTHENTICATED", () -> f.controller.analyse(null,
                    new Dtos.Analyse(RemoteRepo.CHECK_A, SMALL, SMALL), request()));
        }
    }


    @Test
    void theGridChecksTheBufferThenTheReader() throws IOException
    {
        CdtService.Dataset ae = new CdtService.Dataset("AE", null, Map.of(), "---", List.of(),
                List.of());
        try (Fixture f = new Fixture())
        {
            assertRefused(EngineController.TOO_LARGE,
                    () -> f.controller.cdtParse(null, new Dtos.CdtParse(BIG), request()));
            assertRefused("UNAUTHENTICATED",
                    () -> f.controller.cdtParse(null, new Dtos.CdtParse(SMALL), request()));
            assertRefused(EngineController.TOO_LARGE,
                    () -> f.controller.cdtSplice(null, new Dtos.CdtSplice(BIG, ae, null)));
            assertRefused("UNAUTHENTICATED",
                    () -> f.controller.cdtSplice(null, new Dtos.CdtSplice(SMALL, ae, null)));
            assertRefused(EngineController.TOO_LARGE, () -> f.controller.cdtExpectations(null,
                    new Dtos.CdtExpectations(BIG, List.of(), null)));
            assertRefused("UNAUTHENTICATED", () -> f.controller.cdtExpectations(null,
                    new Dtos.CdtExpectations(SMALL, List.of(), null)));
            // exactly the limit is no refusal: the request goes on to the reader gate
            assertRefused("UNAUTHENTICATED", () -> f.controller.cdtParse(null,
                    new Dtos.CdtParse("#".repeat(MAX)), request()));
        }
    }


    @Test
    void aRunChecksPathsAndBuffersBeforeTheReaderAndTheReaderBeforeAdmission() throws IOException
    {
        try (Fixture f = new Fixture())
        {
            assertRefused("BAD_PATH", () -> f.controller.run(null,
                    new Dtos.Run(RemoteRepo.CHECK_A, SMALL, null, RemoteRepo.CHECK_B, SMALL),
                    request()));
            assertTrue(
                    assertRefused(EngineController.TOO_LARGE,
                            () -> f.controller.run(null,
                                    new Dtos.Run(RemoteRepo.CHECK_A, BIG, null,
                                            RemoteRepo.SCENARIO_A, SMALL),
                                    request())).startsWith("content is"));
            assertTrue(
                    assertRefused(EngineController.TOO_LARGE,
                            () -> f.controller.run(null,
                                    new Dtos.Run(RemoteRepo.CHECK_A, SMALL, BIG,
                                            RemoteRepo.SCENARIO_A, SMALL),
                                    request())).startsWith("docs is"));
            // the client's runner is busy: only a request that got past the reader gate sees it
            MockHttpServletRequest anonymous = request();
            try (RunService.Ticket busy = f.runs
                    .admit(RunService.clientRunner(f.clients.key(anonymous)), false))
            {
                assertFalse(busy.anonymous(), "precondition: the runner is held");
                assertRefused("UNAUTHENTICATED", () -> f.controller.run(null,
                        new Dtos.Run(RemoteRepo.CHECK_A, SMALL, null, RemoteRepo.SCENARIO_A, SMALL),
                        anonymous));
            }
        }
    }


    @Test
    void aSignedInUserRunsAsThemselvesNotAsTheirClient() throws IOException
    {
        try (Fixture f = new Fixture())
        {
            try (RunService.Ticket busy = f.runs.admit(RunService.userRunner(USER.id()), false))
            {
                assertFalse(busy.anonymous(), "precondition: the runner is held");
                assertRefused("RUN_IN_PROGRESS", () -> f.controller.run(USER,
                        new Dtos.Run(RemoteRepo.CHECK_A, SMALL, null, RemoteRepo.SCENARIO_A, SMALL),
                        request()));
            }
        }
    }


    @Test
    void aRuleIdHasNoSeparatorAnywhereAndAtMostAHundredCharacters()
    {
        for (String bad : List.of("/CG0001", "\\CG0001", "a/b", ".hidden", "x".repeat(101), " "))
        {
            assertRefused("BAD_REQUEST", () -> EngineController.requireRuleId(bad));
        }
        String longest = "C".repeat(100);
        assertEquals(longest, EngineController.requireRuleId(" " + longest + " "));
        assertEquals("CDISC-CG0001", EngineController.requireRuleId("CDISC-CG0001"));
    }


    @Test
    void eachDistinctFunctionsTextIsOneCachedCatalogue() throws IOException
    {
        try (Fixture f = new Fixture())
        {
            assertEquals(0, f.controller.cachedFunctionCatalogues());
            f.controller.functions("# Functions\n");
            f.controller.functions("# Functions\n");
            assertEquals(1, f.controller.cachedFunctionCatalogues(), "the same text: one entry");
            f.controller.functions("# Other functions\n");
            assertEquals(2, f.controller.cachedFunctionCatalogues());
        }
    }


    @Test
    void eachDistinctDirectivesTextIsOneCachedCatalogue() throws IOException
    {
        try (Fixture f = new Fixture())
        {
            assertEquals(0, f.controller.cachedDirectiveCatalogues());
            List<DirectiveCatalogue.DirectiveInfo> first = f.controller
                    .directives("### #runLevel\n\n`#runLevel <LEVEL>`\n\nThe threshold.\n");
            assertSame(first,
                    f.controller
                            .directives("### #runLevel\n\n`#runLevel <LEVEL>`\n\nThe threshold.\n"),
                    "the same text: the cached catalogue");
            assertEquals(1, f.controller.cachedDirectiveCatalogues());
            assertEquals("The threshold.", first.stream().filter(d -> "#runLevel".equals(d.name()))
                    .findFirst().orElseThrow().summary());
            f.controller.directives("");
            assertEquals(2, f.controller.cachedDirectiveCatalogues());
            for (int i = 0; i < EngineController.MAX_DIRECTIVE_CATALOGUES + 5; i++)
            {
                f.controller.directives("# directives " + i + "\n");
            }
            assertEquals(EngineController.MAX_DIRECTIVE_CATALOGUES,
                    f.controller.cachedDirectiveCatalogues(), "bounded");
        }
    }


    @Test
    void relatedRulesOfAnUnknownOrUnreadableRuleAreNoneNotAFailure() throws Exception
    {
        try (RemoteRepo remote = RemoteRepo.create(tmp.resolve("remote")))
        {
            EditorProperties props = new EditorProperties();
            props.getRepository().setUrl(remote.url());
            props.getRepository().setAllowFile(true); // the fixture remote is file:// (L3)
            props.setWorkspaceRoot(tmp.resolve("ws-related").toString());
            try (Stores stores = Stores.of(props);
                    EngineStore store = new EngineStore((Path) null);
                    PackageStandards standards = new PackageStandards())
            {
                WorkspaceService workspaces = stores.workspaces(props);
                try
                {
                    EngineController controller = new EngineController(
                            stores.access(props, workspaces, new FakeForge()),
                            new RuleAnalyser(store, standards),
                            new CorpusAnalysisIndex(store, standards), store,
                            new RunService(props, store, standards, workspaces), props,
                            new ClientAddress(props));
                    // a check that does not parse: summarised, but without a check document
                    String broken = "CDISC-CG9999";
                    Files.writeString(workspaces.workspace(USER.id(), "main", null).directory()
                            .resolve(CorpusLayout.checkPath("CDISC", broken)), "Core: [\n");
                    MockHttpServletRequest request = new MockHttpServletRequest("GET",
                            "/api/related");
                    MockHttpSession session = new MockHttpSession();
                    Stores.logIn(session, "mw", "main");
                    request.setSession(session);
                    Dtos.Related unknown = controller.related(USER, "CDISC-ZZ0001", request);
                    assertEquals("CDISC-ZZ0001", unknown.rule());
                    assertEquals(List.of(), unknown.related());
                    assertEquals("main", unknown.branch());
                    Dtos.Related unreadable = controller.related(USER, broken, request);
                    assertEquals(List.of(), unreadable.related());
                }
                finally
                {
                    workspaces.closeAll();
                }
            }
        }
    }
}
