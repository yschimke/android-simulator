package ee.schimke.composeai.cli.simulator.desktop

import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageTypeSpecifier
import javax.imageio.metadata.IIOMetadataNode

/**
 * Frames as a looping animated GIF, with the JDK's own writer: each frame gets its own palette,
 * built the same way every run, so the same frames make the same bytes (the PR comment compares
 * renders by hash). GitHub plays a GIF inline, where it shows no video.
 */
internal object AnimatedGif {
  fun write(frames: List<BufferedImage>, delayMs: Int, file: File) {
    require(frames.isNotEmpty())
    val writer = ImageIO.getImageWritersByFormatName("gif").next()
    file.delete()
    ImageIO.createImageOutputStream(file).use { stream ->
      writer.output = stream
      writer.prepareWriteSequence(null)
      frames.forEachIndexed { i, frame ->
        val type = ImageTypeSpecifier.createFromRenderedImage(frame)
        val metadata = writer.getDefaultImageMetadata(type, null)
        val format = metadata.nativeMetadataFormatName
        val root = metadata.getAsTree(format) as IIOMetadataNode
        root.child("GraphicControlExtension").apply {
          setAttribute("disposalMethod", "none")
          setAttribute("userInputFlag", "FALSE")
          setAttribute("transparentColorFlag", "FALSE")
          setAttribute("delayTime", (delayMs / 10).toString())
          setAttribute("transparentColorIndex", "0")
        }
        if (i == 0) {
          // NETSCAPE2.0: loop for ever.
          val app = IIOMetadataNode("ApplicationExtension")
          app.setAttribute("applicationID", "NETSCAPE")
          app.setAttribute("authenticationCode", "2.0")
          app.userObject = byteArrayOf(1, 0, 0)
          root.child("ApplicationExtensions").appendChild(app)
        }
        metadata.setFromTree(format, root)
        writer.writeToSequence(IIOImage(frame, null, metadata), null)
      }
      writer.endWriteSequence()
    }
    writer.dispose()
  }

  private fun IIOMetadataNode.child(name: String): IIOMetadataNode {
    for (i in 0 until length) {
      val node = item(i)
      if (node.nodeName == name) return node as IIOMetadataNode
    }
    return IIOMetadataNode(name).also { appendChild(it) }
  }
}
