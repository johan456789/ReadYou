package me.ash.reader.ui.icons

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

/**
 * Material Symbols Rounded `thumb_up` (weight 400). The legacy Material Icons
 * outlined thumb has a solid cuff and square joins, which looks heavy next to
 * the rounded line icons in the filter bar; the Symbols outline matches them.
 */
object ThumbUpSymbol {

    val Outlined: ImageVector by lazy {
        symbol(
            "Outlined.ThumbUpSymbol",
            "M840-640q32 0 56 24t24 56v80q0 7-2 15t-4 15L794-168q-9 20-30 34t-44 14H280v-520" +
                "l240-238q15-15 35.5-17.5T595-888q19 10 28 28t4 37l-45 183h258Zm-480 34v406h360" +
                "l120-280v-80H480l54-220-174 174ZM160-120q-33 0-56.5-23.5T80-200v-360q0-33 " +
                "23.5-56.5T160-640h120v80H160v360h120v80H160Zm200-80v-406 406Z",
        )
    }

    val Filled: ImageVector by lazy {
        symbol(
            "Filled.ThumbUpSymbol",
            "M840-640q32 0 56 24t24 56v80q0 7-1.5 15t-4.5 15L794-168q-9 20-30 34t-44 14H400" +
                "q-33 0-56.5-23.5T320-200v-407q0-16 6.5-30.5T344-663l217-216q15-14 35.5-17" +
                "t39.5 7q19 10 27.5 28t3.5 37l-45 184h218ZM160-120q-33 0-56.5-23.5T80-200v-360" +
                "q0-33 23.5-56.5T160-640q33 0 56.5 23.5T240-560v360q0 33-23.5 56.5T160-120Z",
        )
    }

    // Symbols paths use a 960-unit viewport shifted up by 960 (viewBox "0 -960 960 960").
    private fun symbol(name: String, pathData: String): ImageVector =
        ImageVector.Builder(
                name = name,
                defaultWidth = 24.dp,
                defaultHeight = 24.dp,
                viewportWidth = 960f,
                viewportHeight = 960f,
            )
            .addGroup(translationY = 960f)
            .addPath(pathData = addPathNodes(pathData), fill = SolidColor(Color.Black))
            .clearGroup()
            .build()
}
