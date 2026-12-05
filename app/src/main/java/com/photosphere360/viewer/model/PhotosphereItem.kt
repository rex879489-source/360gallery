package com.photosphere360.viewer.model

import java.io.File

data class PhotosphereItem(
    val file: File,
    val path: String,
    val name: String,
    val dateMillis: Long,
    val sizeBytes: Long,
    val width: Int,
    val height: Int,
    val cameraTag: String?
)

enum class SortField {
    DATE,
    NAME
}

enum class SortOrder {
    DESC,
    ASC
}
