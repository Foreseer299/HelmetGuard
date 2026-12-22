package com.helmet.guard.ui.icons

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

object GuardIcons {
    val Helmet: ImageVector by lazy {
        vector("Helmet") {
            path(
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(4f, 14f)
                curveTo(4f, 8.8f, 7.6f, 5f, 12.5f, 5f)
                curveTo(17.2f, 5f, 20.5f, 8.5f, 20.5f, 13.5f)
                lineTo(20.5f, 16.5f)
                curveTo(20.5f, 17.6f, 19.6f, 18.5f, 18.5f, 18.5f)
                lineTo(7f, 18.5f)
                curveTo(5.3f, 18.5f, 4f, 17.2f, 4f, 15.5f)
                close()
                moveTo(13f, 10.5f)
                lineTo(20.2f, 11.5f)
                lineTo(20.2f, 14.8f)
                lineTo(13.5f, 14.8f)
                curveTo(12.4f, 14.8f, 11.8f, 13.9f, 11.8f, 12.7f)
                curveTo(11.8f, 11.5f, 12.2f, 10.5f, 13f, 10.5f)
                close()
            }
        }
    }

    val Waveform: ImageVector by lazy {
        vector("Waveform") {
            path(
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 2f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(2.5f, 12f)
                lineTo(6.2f, 12f)
                lineTo(8.8f, 5.5f)
                lineTo(12.2f, 18.5f)
                lineTo(15.3f, 9f)
                lineTo(17.6f, 12f)
                lineTo(21.5f, 12f)
            }
        }
    }

    val History: ImageVector by lazy {
        vector("History") {
            path(
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(4.2f, 8.5f)
                curveTo(5.6f, 5.5f, 8.6f, 3.5f, 12.2f, 3.5f)
                curveTo(17.1f, 3.5f, 21f, 7.4f, 21f, 12.2f)
                curveTo(21f, 17.1f, 17.1f, 21f, 12.2f, 21f)
                curveTo(7.9f, 21f, 4.3f, 17.9f, 3.6f, 13.8f)
                moveTo(3.5f, 4.8f)
                lineTo(3.8f, 8.8f)
                lineTo(7.8f, 8.5f)
                moveTo(12f, 7.5f)
                lineTo(12f, 12.2f)
                lineTo(15.4f, 14.3f)
            }
        }
    }

    val Bolt: ImageVector by lazy {
        vector("Bolt") {
            path(
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(13.2f, 3f)
                lineTo(5.5f, 13.2f)
                lineTo(11.5f, 13.2f)
                lineTo(10.8f, 21f)
                lineTo(18.5f, 10.8f)
                lineTo(12.5f, 10.8f)
                close()
            }
        }
    }

    val Gyro: ImageVector by lazy {
        vector("Gyro") {
            path(
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 1.85f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(20.5f, 12f)
                curveTo(20.5f, 14.8f, 16.7f, 17f, 12f, 17f)
                curveTo(7.3f, 17f, 3.5f, 14.8f, 3.5f, 12f)
                curveTo(3.5f, 9.2f, 7.3f, 7f, 12f, 7f)
                curveTo(16.7f, 7f, 20.5f, 9.2f, 20.5f, 12f)
                close()
                moveTo(12f, 3.5f)
                curveTo(14.8f, 3.5f, 17f, 7.3f, 17f, 12f)
                curveTo(17f, 16.7f, 14.8f, 20.5f, 12f, 20.5f)
                curveTo(9.2f, 20.5f, 7f, 16.7f, 7f, 12f)
                curveTo(7f, 7.3f, 9.2f, 3.5f, 12f, 3.5f)
                close()
            }
        }
    }

    val Battery: ImageVector by lazy {
        vector("Battery") {
            path(
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(4.5f, 7.5f)
                lineTo(17.5f, 7.5f)
                curveTo(18.6f, 7.5f, 19.5f, 8.4f, 19.5f, 9.5f)
                lineTo(19.5f, 14.5f)
                curveTo(19.5f, 15.6f, 18.6f, 16.5f, 17.5f, 16.5f)
                lineTo(4.5f, 16.5f)
                curveTo(3.4f, 16.5f, 2.5f, 15.6f, 2.5f, 14.5f)
                lineTo(2.5f, 9.5f)
                curveTo(2.5f, 8.4f, 3.4f, 7.5f, 4.5f, 7.5f)
                close()
                moveTo(21.5f, 10.3f)
                lineTo(21.5f, 13.7f)
                moveTo(6.5f, 10.5f)
                lineTo(6.5f, 13.5f)
                moveTo(10f, 10.5f)
                lineTo(10f, 13.5f)
                moveTo(13.5f, 10.5f)
                lineTo(13.5f, 13.5f)
            }
        }
    }

    val Radar: ImageVector by lazy {
        vector("Radar") {
            path(
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(20.5f, 12f)
                curveTo(20.5f, 16.7f, 16.7f, 20.5f, 12f, 20.5f)
                curveTo(7.3f, 20.5f, 3.5f, 16.7f, 3.5f, 12f)
                curveTo(3.5f, 7.3f, 7.3f, 3.5f, 12f, 3.5f)
                curveTo(16.7f, 3.5f, 20.5f, 7.3f, 20.5f, 12f)
                close()
                moveTo(16f, 12f)
                curveTo(16f, 14.2f, 14.2f, 16f, 12f, 16f)
                curveTo(9.8f, 16f, 8f, 14.2f, 8f, 12f)
                curveTo(8f, 9.8f, 9.8f, 8f, 12f, 8f)
                moveTo(12f, 12f)
                lineTo(17.8f, 6.2f)
            }
        }
    }

    val Bluetooth: ImageVector by lazy {
        vector("Bluetooth") {
            path(
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(7f, 7.5f)
                lineTo(17f, 16.5f)
                lineTo(12f, 21f)
                lineTo(12f, 3f)
                lineTo(17f, 7.5f)
                lineTo(7f, 16.5f)
            }
        }
    }

    val Sms: ImageVector by lazy {
        vector("Sms") {
            path(
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(5.5f, 4.5f)
                lineTo(18.5f, 4.5f)
                curveTo(19.6f, 4.5f, 20.5f, 5.4f, 20.5f, 6.5f)
                lineTo(20.5f, 15.5f)
                curveTo(20.5f, 16.6f, 19.6f, 17.5f, 18.5f, 17.5f)
                lineTo(8.5f, 17.5f)
                lineTo(4f, 20.5f)
                lineTo(4f, 6.5f)
                curveTo(4f, 5.4f, 4.4f, 4.5f, 5.5f, 4.5f)
                close()
                moveTo(8.2f, 9.5f)
                lineTo(15.8f, 9.5f)
                moveTo(8.2f, 13f)
                lineTo(13.2f, 13f)
            }
        }
    }

    val Speaker: ImageVector by lazy {
        vector("Speaker") {
            path(
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(4f, 9.5f)
                lineTo(7.8f, 9.5f)
                lineTo(12.8f, 5.2f)
                lineTo(12.8f, 18.8f)
                lineTo(7.8f, 14.5f)
                lineTo(4f, 14.5f)
                close()
                moveTo(16.2f, 9f)
                curveTo(17.5f, 10.5f, 17.5f, 13.5f, 16.2f, 15f)
                moveTo(18.8f, 6.6f)
                curveTo(21.2f, 9.6f, 21.2f, 14.4f, 18.8f, 17.4f)
            }
        }
    }

    val ShieldCheck: ImageVector by lazy {
        vector("ShieldCheck") {
            path(
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(12f, 3f)
                lineTo(5f, 5.8f)
                lineTo(5f, 11.4f)
                curveTo(5f, 16f, 8f, 19.8f, 12f, 21f)
                curveTo(16f, 19.8f, 19f, 16f, 19f, 11.4f)
                lineTo(19f, 5.8f)
                close()
                moveTo(9f, 12.2f)
                lineTo(11.1f, 14.3f)
                lineTo(15.2f, 9.8f)
            }
        }
    }

    val SimCard: ImageVector by lazy {
        vector("SimCard") {
            path(
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(7f, 3.5f)
                lineTo(14.5f, 3.5f)
                lineTo(18.5f, 7.5f)
                lineTo(18.5f, 18.5f)
                curveTo(18.5f, 19.6f, 17.6f, 20.5f, 16.5f, 20.5f)
                lineTo(7f, 20.5f)
                curveTo(5.9f, 20.5f, 5f, 19.6f, 5f, 18.5f)
                lineTo(5f, 5.5f)
                curveTo(5f, 4.4f, 5.9f, 3.5f, 7f, 3.5f)
                close()
                moveTo(9f, 11.5f)
                lineTo(15f, 11.5f)
                lineTo(15f, 16.5f)
                lineTo(9f, 16.5f)
                close()
            }
        }
    }

    val Tune: ImageVector by lazy {
        vector("Tune") {
            path(
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(4f, 7f)
                lineTo(20f, 7f)
                moveTo(4f, 17f)
                lineTo(20f, 17f)
                moveTo(9f, 4.5f)
                lineTo(9f, 9.5f)
                moveTo(15f, 14.5f)
                lineTo(15f, 19.5f)
            }
        }
    }

    val Power: ImageVector by lazy {
        vector("Power") {
            path(
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(4.2f, 17.2f)
                curveTo(2.9f, 14.1f, 3.8f, 10.1f, 6.4f, 7.6f)
                curveTo(9.5f, 4.5f, 14.5f, 4.5f, 17.6f, 7.6f)
                curveTo(20.2f, 10.1f, 21.1f, 14.1f, 19.8f, 17.2f)
                moveTo(12f, 14.8f)
                lineTo(16.1f, 10.2f)
                moveTo(13.6f, 14.8f)
                curveTo(13.6f, 15.7f, 12.9f, 16.4f, 12f, 16.4f)
                curveTo(11.1f, 16.4f, 10.4f, 15.7f, 10.4f, 14.8f)
                curveTo(10.4f, 13.9f, 11.1f, 13.2f, 12f, 13.2f)
                curveTo(12.9f, 13.2f, 13.6f, 13.9f, 13.6f, 14.8f)
                close()
                moveTo(7.2f, 18.5f)
                lineTo(16.8f, 18.5f)
            }
        }
    }

    private fun vector(name: String, block: ImageVector.Builder.() -> Unit): ImageVector =
        ImageVector.Builder(
            name = name,
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f
        ).apply(block).build()
}
