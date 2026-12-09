package ar.edu.um.programacion2.catalogo.config;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;

import ar.edu.um.programacion2.catalogo.IntegrationTest;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.MockMvc;

/**
 * CORS por la cadena de seguridad real (#42): un preflight de cualquier origen, a un endpoint de usuario, al de servicio
 * o a uno público, no recibe {@code Access-Control-Allow-Origin}, así que un navegador no deja leer la respuesta. Se
 * afirma la ausencia del header y no el status: el catálogo no llama a {@code http.cors()}, así que el preflight a un
 * endpoint protegido lo corta la seguridad con {@code 401}, y eso es un detalle del cableado, no de la decisión.
 */
@AutoConfigureMockMvc
@IntegrationTest
class CorsSinOrigenesIT {

    @Autowired
    private MockMvc mvc;

    @ParameterizedTest
    @CsvSource(
        {
            "/api/categories, http://localhost:9000",
            "/api/categories, http://example.com",
            "/api/professionals, http://example.com",
            "/api/service/professionals/202/agenda, http://example.com",
            "/management/health, http://example.com",
        }
    )
    void unPreflightNoRecibeAccessControlAllowOrigin(String ruta, String origen) throws Exception {
        mvc
            .perform(options(ruta).header(HttpHeaders.ORIGIN, origen).header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "GET"))
            .andExpect(header().doesNotExist(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN));
    }
}
