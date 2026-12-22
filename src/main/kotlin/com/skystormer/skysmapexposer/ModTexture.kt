package com.skystormer.skysmapexposer

import com.mojang.blaze3d.platform.NativeImage
import net.minecraft.client.Minecraft
import net.minecraft.resources.Identifier
//? if >=26.4 {
/*import net.minecraft.client.renderer.texture.ExternalTextureProvider
import net.minecraft.client.renderer.texture.TextureResources
*///?} else {
import net.minecraft.client.renderer.texture.DynamicTexture
//?}
//? if >=26.3 {
import com.mojang.renderpearl.api.textures.GpuTextureView
//?} else {
/*import com.mojang.blaze3d.textures.GpuTextureView
*///?}

/**
 * A picture the mod made, put on the GPU: a tile, a marker icon, a picture over JourneyMap's map.
 * 26.4 dropped `DynamicTexture` for a texture held by whoever made it and lent to the texture
 * manager by name; this is either, as the version has it.
 *
 * Takes [image]: 26.4 uploads it and closes it at once, older versions keep it inside the texture
 * and close it with it. Either way the caller must not use it afterwards. Client thread only.
 */
class ModTexture(label: String, image: NativeImage) : AutoCloseable {

    //? if >=26.4 {
    /*private val texture = TextureResources.from2dImage({ label }, image).also { image.close() }
    val view: GpuTextureView get() = texture.textureView()
    *///?} else {
    private val texture = DynamicTexture({ label }, image)
    val view: GpuTextureView get() = texture.textureView
    //?}

    /** The name it is registered under, so other maps (JourneyMap) can draw it by name. */
    private var location: Identifier? = null

    /** Registers it under [location] as well; [close] takes the name back. Returns itself. */
    fun register(location: Identifier): ModTexture {
        //? if >=26.4 {
        /*Minecraft.getInstance().textureManager.registerProvider(location, ExternalTextureProvider(texture))
        *///?} else {
        Minecraft.getInstance().textureManager.register(location, texture)
        //?}
        this.location = location
        return this
    }

    /** Frees the texture, and its name if it has one. */
    override fun close() {
        val registered = location
        location = null
        if (registered != null) Minecraft.getInstance().textureManager.release(registered)
        //? if >=26.4 {
        /*texture.close()
        *///?} else {
        // Releasing the name closed it already.
        if (registered == null) texture.close()
        //?}
    }

    companion object {
        /** The picture of a texture registered under [location], the game's own or ours. */
        fun viewOf(location: Identifier): GpuTextureView =
            //? if >=26.4 {
            /*Minecraft.getInstance().textureManager.getTexture(location).textureView()
            *///?} else {
            Minecraft.getInstance().textureManager.getTexture(location).textureView
            //?}
    }
}
