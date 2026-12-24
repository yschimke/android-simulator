package ee.schimke.composeai.cli.simulator

import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

/** What `uiautomator dump` writes: the active window's nodes, Compose's among them. */
internal object UiAutomatorDump {
  private val BOUNDS = Regex("""\[(-?\d+),(-?\d+)]\[(-?\d+),(-?\d+)]""")

  fun nodes(xml: ByteArray): List<ApksimBridge.Node> {
    val factory =
      DocumentBuilderFactory.newInstance().apply {
        setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
      }
    val found = factory.newDocumentBuilder().parse(xml.inputStream()).getElementsByTagName("node")
    return (0 until found.length).mapNotNull { node(found.item(it) as Element) }
  }

  private fun node(element: Element): ApksimBridge.Node? {
    fun text(name: String) = element.getAttribute(name).ifEmpty { null }
    val bounds = BOUNDS.matchEntire(element.getAttribute("bounds")) ?: return null
    return ApksimBridge.Node(
      cls = text("class"),
      text = text("text"),
      desc = text("content-desc"),
      resourceId = text("resource-id"),
      bounds = bounds.groupValues.drop(1).map(String::toInt),
      clickable = element.getAttribute("clickable") == "true",
      window = null,
      focused = element.getAttribute("focused") == "true",
    )
  }
}
