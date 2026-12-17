package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

import java.util.Arrays;
import org.json.JSONObject;
import org.junit.Test;

/** One view's projects.order per machine, read on the profile's connection revision. */
public final class HostOrdersTest {
    private static JSONObject order(String first) throws Exception {
        return new JSONObject().put("groups", new org.json.JSONArray().put(first));
    }

    @Test public void aReadWithoutAnOrderKeepsTheLastAndTheSameOrderStays() throws Exception {
        HostOrders orders = new HostOrders();
        JSONObject zeta = order("zeta");
        orders.read("laptop", "rev-1", zeta);
        orders.read("laptop", "rev-1", null);
        assertSame(zeta, orders.of("laptop", "rev-1"));
        JSONObject again = order("zeta");
        orders.read("laptop", "rev-1", again);
        assertEquals(zeta.toString(), orders.of("laptop", "rev-1").toString());
        assertNull("never read", orders.of("server", "rev-1"));
        assertNull(orders.of(null, "rev-1"));
    }

    @Test public void aNewConnectionRevisionDropsTheOldOrder() throws Exception {
        HostOrders orders = new HostOrders();
        orders.read("laptop", "rev-1", order("zeta"));
        // The profile now points at another core: the old core's order is not its order.
        assertNull(orders.of("laptop", "rev-2"));
        orders.read("laptop", "rev-2", null);
        assertNull("a read on the new revision without one leaves none", orders.of("laptop", "rev-2"));
        assertNull("and the old one is gone", orders.of("laptop", "rev-1"));
        JSONObject alpha = order("alpha");
        orders.read("laptop", "rev-2", alpha);
        assertSame(alpha, orders.of("laptop", "rev-2"));
    }

    @Test public void aDiskCopyOnlyFillsASlotItsRevisionHasNotRead() throws Exception {
        HostOrders orders = new HostOrders();
        JSONObject cached = order("cached");
        orders.seed("laptop", "rev-1", "rev-0", cached);
        assertNull("kept under another revision", orders.of("laptop", "rev-1"));
        orders.seed("laptop", "rev-1", "rev-1", cached);
        assertSame(cached, orders.of("laptop", "rev-1"));
        JSONObject live = order("live");
        orders.read("laptop", "rev-1", live);
        orders.seed("laptop", "rev-1", "rev-1", order("older"));
        assertSame("never over a read", live, orders.of("laptop", "rev-1"));
        orders.seed("laptop", "rev-1", null, order("x"));
        orders.seed("laptop", null, null, order("x"));
        assertSame(live, orders.of("laptop", "rev-1"));
    }

    @Test public void aMachineNoLongerSavedIsForgotten() throws Exception {
        HostOrders orders = new HostOrders();
        orders.read("laptop", "rev-1", order("a"));
        orders.read("server", "rev-1", order("b"));
        orders.keepOnly(Arrays.asList("server"));
        assertNull(orders.of("laptop", "rev-1"));
        assertEquals("b", orders.of("server", "rev-1").getJSONArray("groups").getString(0));
    }
}
