package com.zerotreedelta.merge.net;

import org.junit.Test;

import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class JsonTest {

    @Test
    public void parsesFlyStoShapes() {
        Map<String, Object> m = Json.obj(Json.parse(
                "{\"logs\":[{\"id\":\"q14dxahj\",\"parameters\":[{\"name\":\"Tags\",\"value\":\"edm-2609, edm-offset+415s\"}]}],"
                        + "\"next\":null,\"processed\":true,\"n\":-1.5e2,\"s\":\"a\\\"b\\u00e9\"}"));
        List<Object> logs = Json.arr(m.get("logs"));
        assertEquals("q14dxahj", Json.str(Json.obj(logs.get(0)).get("id")));
        assertNull(m.get("next"));
        assertEquals(Boolean.TRUE, m.get("processed"));
        assertEquals(-150.0, (Double) m.get("n"), 0);
        assertEquals("a\"b\u00e9", m.get("s"));
    }

    @Test(expected = IllegalArgumentException.class)
    public void rejectsGarbage() {
        Json.parse("{\"a\":}");
    }

    @Test
    public void keepsFieldOrder() {
        // S3 wants the signed fields in the order Savvy returns them
        Map<String, Object> f = Json.obj(Json.parse("{\"key\":1,\"AWSAccessKeyId\":2,\"policy\":3,\"signature\":4}"));
        assertTrue(f.keySet().toString().equals("[key, AWSAccessKeyId, policy, signature]"));
    }
}
