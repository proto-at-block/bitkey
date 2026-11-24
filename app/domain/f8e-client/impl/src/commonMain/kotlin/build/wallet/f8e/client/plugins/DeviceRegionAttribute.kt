package build.wallet.f8e.client.plugins

import io.ktor.client.request.HttpRequestBuilder
import io.ktor.util.AttributeKey

internal val DeviceRegionAttribute = AttributeKey<String>("device-region")

/** Uses the request's effective country for region-based feature targeting. */
internal fun HttpRequestBuilder.withDeviceRegion(country: String) {
  attributes.put(DeviceRegionAttribute, country)
}
