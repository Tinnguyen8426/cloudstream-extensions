package com.subtitlesuite.util

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule

/**
 * One shared Jackson mapper for the whole AI subtitle pipeline.
 *
 * Every `ObjectMapper()` costs a few hundred KB of metadata caches; the suite
 * previously created ten of them. Classes that add their own configuration
 * (custom serializers, visibility) keep a private mapper on top of this one.
 */
object AiJson {
    val mapper: ObjectMapper by lazy {
        ObjectMapper().registerKotlinModule()
    }
}
