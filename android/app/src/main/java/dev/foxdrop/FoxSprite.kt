package dev.foxdrop

// GENERATED from the Clay fox (~/.config/quickshell/clay/modules/foxsprite.js), the original pixel fox drawn for
// the user's desktop. Runs: x, y, length, colour key (as char code). Regenerate rather than edit by hand.
internal object FoxSprite {
    const val W = 20
    const val H = 13
    val PALETTE = mapOf('o' to 0xFFD97757.toInt(), 'd' to 0xFFB9603F.toInt(), 'l' to 0xFFF0A07A.toInt(), 'w' to 0xFFEDE8DF.toInt(), 'k' to 0xFF1A1513.toInt(), 'b' to 0xFF3A2A24.toInt())
    val BODY = intArrayOf(2,0,1,'o'.code, 1,1,2,'o'.code, 1,2,1,'o'.code, 2,2,1,'l'.code, 3,2,1,'o'.code, 10,2,1,'o'.code, 11,2,1,'l'.code, 12,2,1,'o'.code, 1,3,1,'o'.code, 2,3,1,'l'.code, 3,3,8,'o'.code, 11,3,1,'l'.code, 12,3,1,'o'.code, 0,4,14,'o'.code, 0,5,14,'o'.code, 0,6,2,'w'.code, 2,6,11,'o'.code, 13,6,1,'w'.code, 1,7,5,'w'.code, 6,7,2,'k'.code, 8,7,5,'w'.code, 2,8,10,'w'.code, 13,8,1,'o'.code, 3,9,2,'o'.code, 5,9,4,'w'.code, 9,9,2,'o'.code, 12,9,2,'o'.code, 2,10,3,'o'.code, 5,10,4,'w'.code, 9,10,5,'o'.code, 2,11,4,'o'.code, 6,11,2,'w'.code, 8,11,4,'o'.code, 12,11,2,'d'.code, 3,12,2,'b'.code, 5,12,4,'o'.code, 9,12,2,'b'.code)
    val TAIL = arrayOf(intArrayOf(17,5,2,'w'.code, 14,6,1,'w'.code, 16,6,1,'o'.code, 17,6,2,'w'.code, 14,7,3,'o'.code, 14,8,3,'o'.code, 14,9,2,'o'.code), intArrayOf(18,5,2,'w'.code, 14,6,1,'w'.code, 17,6,1,'o'.code, 18,6,2,'w'.code, 15,7,3,'o'.code, 14,8,3,'o'.code, 14,9,2,'o'.code), intArrayOf(18,5,2,'w'.code, 14,6,1,'w'.code, 17,6,1,'o'.code, 18,6,2,'w'.code, 15,7,3,'o'.code, 14,8,3,'o'.code, 14,9,2,'o'.code))
    val EAR = arrayOf(intArrayOf(11,0,1,'o'.code, 11,1,2,'o'.code), intArrayOf(12,0,1,'o'.code, 11,1,2,'o'.code))
    val EYES_OPEN = intArrayOf(3,5,1,'k'.code, 10,5,1,'k'.code)
    val EYES_CLOSED = intArrayOf(2,5,2,'b'.code, 10,5,2,'b'.code)
    val EYES_HAPPY = intArrayOf(3,4,1,'k'.code, 10,4,1,'k'.code, 2,5,1,'k'.code, 4,5,1,'k'.code, 9,5,1,'k'.code, 11,5,1,'k'.code)
}
