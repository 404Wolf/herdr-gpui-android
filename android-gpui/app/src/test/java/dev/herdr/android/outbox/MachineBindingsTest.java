package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.util.Collections;
import java.util.List;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** §1.1: a profile revision reaches a machine only by its own hello; collisions are refused (E10, E11). */
public final class MachineBindingsTest {
    @Rule public final TemporaryFolder dir = new TemporaryFolder();

    private static final MachineKey A = Machines.of("A");

    private MachineBindings fresh() {
        MachineBindings bindings = new MachineBindings(new File(dir.getRoot(), MachineBindings.FILE_NAME));
        bindings.load();
        return bindings;
    }

    @Test public void theMachineKeyIsTheCoreIdAndTheHostKeyTogether() {
        assertEquals(MachineKey.of("c", "k"), MachineKey.of("c", "k"));
        assertFalse(MachineKey.of("c", "k").equals(MachineKey.of("c", "other key")));
        assertNull(MachineKey.of("", "k"));
        assertNull(MachineKey.of("c", null));
        assertNull(MachineKey.of("c\n", "k"));
    }

    @Test public void e10_anEditedProfileIsUnboundUntilItsOwnHello() {
        MachineBindings bindings = fresh();
        MachineKey a = MachineKey.of("core-a", "key-a");
        MachineKey b = MachineKey.of("core-b", "key-b");
        assertTrue(bindings.bind("p", "rev1", "default", "home", a).bound());
        assertEquals(a, bindings.machine("p", "rev1"));
        // Edited to another machine: a new revision, unbound, shows and sends nothing of A's.
        assertNull(bindings.machine("p", "rev2"));
        assertTrue(bindings.bind("p", "rev2", "default", "home", b).bound());
        assertEquals(b, bindings.machine("p", "rev2"));
        // Survives a restart.
        MachineBindings again = fresh();
        assertEquals(a, again.machine("p", "rev1"));
        assertEquals(b, again.machine("p", "rev2"));
    }

    @Test public void e11_aCloneWithItsOwnHostKeyIsAnotherMachine() {
        MachineBindings bindings = fresh();
        assertTrue(bindings.bind("pa", "r", "offA", "A", MachineKey.of("core-1", "key-a")).bound());
        // offC: offA's state copied, behind another sshd with its own host key.
        assertTrue(bindings.bind("pc", "r", "offA", "C", MachineKey.of("core-1", "key-c")).bound());
        assertFalse(bindings.machine("pa", "r").equals(bindings.machine("pc", "r")));
    }

    @Test public void e11_aSecondSessionReportingABoundMachineIsRefusedAndWorksLiveOnly() {
        MachineBindings bindings = fresh();
        MachineKey a = MachineKey.of("core-1", "key-a");
        assertTrue(bindings.bind("pa", "r", "offA", "A", a).bound());
        // Two profiles on the same session share one machine.
        assertTrue(bindings.bind("pa2", "r", "offA", "A again", a).bound());
        MachineBindings.Binding refused = bindings.bind("pb", "r", "offB", "B", a);
        assertFalse(refused.bound());
        assertEquals("A", refused.refusedBy);
        assertNull("refused: no machine, so nothing is held or offered", bindings.machine("pb", "r"));
        assertEquals("A", fresh().binding("pb", "r").refusedBy);
        // The first binding keeps its machine.
        assertEquals(a, bindings.machine("pa", "r"));
    }

    @Test public void evictionNeverHandsHeldRowsToACopiedSession() {
        MachineBindings bindings = new MachineBindings(new File(dir.getRoot(), MachineBindings.FILE_NAME));
        bindings.load();
        Outbox outbox = new Outbox(new File(dir.getRoot(), Outbox.FILE_NAME));
        outbox.load();
        assertTrue(bindings.bind("orig", "r", "offA", "original", A, outbox.all()).bound());
        Outbox.Message row = outbox.add("m", Targets.of(A, "orig", "offA", "t1"), "held for the original",
                Messages.at(1));
        // 64 other revisions later the original binding has aged out of the store...
        for (int i = 0; i < MachineBindings.MAX_BINDINGS + 1; i++) {
            bindings.bind("other" + i, "r", "s" + i, "other " + i, MachineKey.of("core" + i, "key" + i), outbox.all());
        }
        MachineBindings reloaded = new MachineBindings(new File(dir.getRoot(), MachineBindings.FILE_NAME));
        reloaded.load();
        // ...but while a row is held for it, its session still owns that machine.
        assertEquals(A, reloaded.machine("orig", "r"));
        MachineBindings.Binding copy = reloaded.bind("copy", "r", "offCopy", "copied", A, outbox.all());
        assertFalse("a copied session reporting the same machine is refused", copy.bound());
        assertNull(reloaded.machine("copy", "r"));
        assertEquals(row.id, outbox.offer(new Outbox.Live(A, "orig", "t1", 7L)).id);
    }

    @Test public void heldRowsAloneRefuseAnotherSessionEvenWithNoBindingLeft() {
        MachineBindings bindings = new MachineBindings(new File(dir.getRoot(), MachineBindings.FILE_NAME));
        bindings.load();
        List<Outbox.Message> held = Collections.singletonList(new Outbox.Message("m", Targets.of(A, "orig", "offA", "t1"),
                "x", Messages.at(1), Outbox.State.PENDING, null, false, 0, ""));
        MachineBindings.Binding copy = bindings.bind("copy", "r", "offCopy", "copied", A, held);
        assertFalse(copy.bound());
        assertEquals("computer orig", copy.refusedBy);
        assertTrue("the same session shares it", bindings.bind("orig2", "r", "offA", "again", A, held).bound());
    }

    @Test public void noBindingIsMadeBeforeTheHeldRowsAreRead() {
        Outbox notRead = new Outbox(new File(dir.getRoot(), Outbox.FILE_NAME));
        assertFalse(MachineBindings.mayBind(notRead));
        notRead.load();
        assertTrue(MachineBindings.mayBind(notRead));
    }
}
