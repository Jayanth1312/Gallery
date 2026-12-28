package dev.bloodnative.tour;

import java.util.Locale;

final class MediaFilter {
    static final int PHOTO=1, VIDEO=2, CAPTURES=4, FAVOURITES=8, STANDARD=16;

    static int toggle(int mask,int option) {
        if (option==0) return 0;
        if (option==PHOTO || option==VIDEO) {
            if ((mask & option)!=0) return mask & ~option;
            return (mask & ~(PHOTO|VIDEO)) | option;
        }
        return mask ^ option;
    }

    static boolean matches(int mask,boolean video,String directory,String name,boolean favourite) {
        if ((mask & (video ? PHOTO : VIDEO))!=0) return false;
        if ((mask & FAVOURITES)!=0 && !favourite) return false;
        if ((mask & (CAPTURES|STANDARD))==0) return true;
        String path=directory.substring(directory.indexOf(':')+1).toLowerCase(Locale.ROOT);
        String source=(path+"/"+(name==null ? "" : name.toLowerCase(Locale.ROOT)))
            .replace(" ","").replace("_","").replace("-","");
        boolean capture=source.contains("screenshot") || source.contains("screenrecord") ||
            source.contains("screencapture") || source.contains("screencast");
        if ((mask & CAPTURES)!=0 && !capture) return false;
        // MediaStore exposes paths, not another gallery's custom album definitions.
        return (mask & STANDARD)==0 || capture || path.startsWith("dcim/") ||
            path.startsWith("download/") || path.startsWith("android/media/") ||
            path.equals("pictures/") || path.equals("movies/") || path.startsWith("whatsapp/media/");
    }
}
