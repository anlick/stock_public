package idv.anlick.stock.web;

import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.stereotype.Component;

/**
 * 網址裡的 {@code %2F}（例如 {@code /api/ledger/edit%2f..}）原樣交給 {@link LocalOnlyFilter}，由它回 404。
 * Tomcat 預設在進到程式之前就回 400；filter 只放行完全相同的原始網址，所以原樣交過去也拿不到其他檔案。
 */
@Component
@ConditionalOnWebApplication
public class EncodedSlashCustomizer implements WebServerFactoryCustomizer<TomcatServletWebServerFactory> {

    @Override
    public void customize(TomcatServletWebServerFactory factory) {
        factory.addConnectorCustomizers(connector -> connector.setEncodedSolidusHandling("passthrough"));
    }
}
