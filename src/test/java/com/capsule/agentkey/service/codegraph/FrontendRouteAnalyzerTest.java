package com.capsule.agentkey.service.codegraph;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** M4b：前端调用点只认字面量，动态模板不猜。 */
class FrontendRouteAnalyzerTest {

    @Test
    void extractsClientAndFetchCallsWithFunctionNames() {
        String source = """
                export function loadOrders() {
                  return http.get('/api/orders');
                }

                export const getOrder = async () => {
                  return axios.get<never, ApiResponse<Order>>('/api/orders/42?full=true');
                };

                export async function createOrder(body: Order) {
                  return fetch('/api/orders', { method: 'POST', body: JSON.stringify(body) });
                }
                """;

        List<FrontendRouteAnalyzer.CallSite> calls = FrontendRouteAnalyzer.analyze(source);

        assertEquals(3, calls.size());
        assertEquals(2, calls.get(0).line());
        assertEquals("GET", calls.get(0).httpMethod());
        assertEquals("/api/orders", calls.get(0).path());
        assertEquals("loadOrders", calls.get(0).functionName());
        assertEquals("getOrder", calls.get(1).functionName());
        assertEquals("POST", calls.get(2).httpMethod());
        assertEquals("createOrder", calls.get(2).functionName());
    }

    @Test
    void skipsTemplateLiteralsAndNonClientReceivers() {
        String source = """
                export function dynamic(id: string) {
                  return http.get(`/api/orders/${id}`);
                }

                export function local() {
                  return cache.get('/api/orders');
                }

                export function dynamicFetch(id: string) {
                  return fetch(`/api/orders/${id}`);
                }
                """;

        assertTrue(FrontendRouteAnalyzer.analyze(source).isEmpty());
    }
}
