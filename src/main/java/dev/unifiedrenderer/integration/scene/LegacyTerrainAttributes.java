package dev.unifiedrenderer.integration.scene;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.joml.Vector3f;

/**
 * Original implementation of the observed terrain quad attribute policy: diagonal-cross face
 * normal, one triangle's UV derivatives, and alternate-triangle recovery. Inputs are the four
 * actual ordered vertices before reference vertex compression. No block ID, color, light,
 * normal-matrix transform or native resource is invented here.
 */
public final class LegacyTerrainAttributes {
    public record Vertex(float x,float y,float z,float u,float v) {
        public Vertex { finite(x,y,z,u,v); }
    }
    public record Vec2(float x,float y) { public Vec2 { finite(x,y); } }
    public record Vec3(float x,float y,float z) { public Vec3 { finite(x,y,z); } }
    public record Vec4(float x,float y,float z,float w) { public Vec4 { finite(x,y,z,w); } }
    public enum Triangle { FIRST, ALTERNATE }
    /** All four vertices receive this common normal/tangent/midpoint, including nonplanar quads. */
    public record Quad(Vec3 normal,Vec4 tangent,Vec2 midpointUv,Triangle tangentTriangle) {
        public Quad { Objects.requireNonNull(normal);Objects.requireNonNull(tangent);Objects.requireNonNull(midpointUv);Objects.requireNonNull(tangentTriangle); }
    }
    /** Undefined geometry is an unavailable host input, never a synthetic up normal or tangent. */
    public record Derivation(Optional<Quad> quad,String unavailableReason) {
        public Derivation {
            Objects.requireNonNull(quad);Objects.requireNonNull(unavailableReason);
            if(quad.isPresent()!=unavailableReason.isEmpty())throw new IllegalArgumentException("Attribute availability and reason disagree");
        }
        public boolean available(){return quad.isPresent();}
    }
    private LegacyTerrainAttributes(){}

    public static Derivation derive(List<Vertex> vertices){
        Objects.requireNonNull(vertices,"actual ordered quad vertices");
        var stable=List.copyOf(vertices);
        if(stable.size()!=4)throw new IllegalArgumentException("Exactly four actual ordered vertices are required");
        return derive(stable.get(0),stable.get(1),stable.get(2),stable.get(3));
    }
    public static Derivation derive(Vertex a,Vertex b,Vertex c,Vertex d){
        Objects.requireNonNull(a);Objects.requireNonNull(b);Objects.requireNonNull(c);Objects.requireNonNull(d);
        var basis=new Basis();
        String reason=basis.derive(new float[]{a.x,b.x,c.x,d.x},new float[]{a.y,b.y,c.y,d.y},new float[]{a.z,b.z,c.z,d.z},new float[]{a.u,b.u,c.u,d.u},new float[]{a.v,b.v,c.v,d.v});
        return reason.isEmpty()?new Derivation(Optional.of(basis.quad()),""):new Derivation(Optional.empty(),reason);
    }

    /** What {@link #derive} finds, in fields that the next quad overwrites. */
    static final class Basis {
        float normalX,normalY,normalZ,tangentX,tangentY,tangentZ,handedness,midU,midV;private Triangle triangle;private boolean zero;
        private final Vector3f normal=new Vector3f();

        Quad quad(){return new Quad(new Vec3(normalX,normalY,normalZ),new Vec4(tangentX,tangentY,tangentZ,handedness),new Vec2(midU,midV),triangle);}

        /** @return why the quad has no attributes, or an empty text */
        String derive(float[] x,float[] y,float[] z,float[] u,float[] v){
            for(int i=0;i<4;i++)finite(x[i],y[i],z[i],u[i],v[i]);
            float ax=x[2]-x[0],ay=y[2]-y[0],az=z[2]-z[0];
            float bx=x[3]-x[1],by=y[3]-y[1],bz=z[3]-z[1];
            // Diagonals treat both halves of a nonplanar quad consistently. Use the game's JOML
            // normalization convention rather than silently choosing a first-triangle face normal.
            normal.set(ay*bz-az*by,az*bx-ax*bz,ax*by-ay*bx).normalize();
            normalX=normal.x;normalY=normal.y;normalZ=normal.z;
            if(!isFinite(normalX,normalY,normalZ))return "Quad diagonal-cross normal is undefined or nonfinite";
            boolean found=tangent(x,y,z,u,v,0,1,2);triangle=Triangle.FIRST;
            if(!found&&zero){found=tangent(x,y,z,u,v,2,3,0);triangle=Triangle.ALTERNATE;}
            if(!found)return zero?"Both reference triangle tangents are zero":"Reference triangle tangent calculation is nonfinite";
            midU=(((0+u[0])+u[1])+u[2])+u[3];midV=(((0+v[0])+v[1])+v[2])+v[3];
            midU*=0.25f;midV*=0.25f;
            return isFinite(midU,midV)?"":"Quad UV midpoint is nonfinite";
        }

        /** The tangent of one triangle. @return false without one; {@link #zero} then tells whether it was zero */
        private boolean tangent(float[] x,float[] y,float[] z,float[] u,float[] v,int a,int b,int c){
            zero=false;
            float ex=x[b]-x[a],ey=y[b]-y[a],ez=z[b]-z[a];
            float fx=x[c]-x[a],fy=y[c]-y[a],fz=z[c]-z[a];
            float du=u[b]-u[a],dv=v[b]-v[a],eu=u[c]-u[a],ev=v[c]-v[a];
            float determinant=du*ev-eu*dv;
            // The observed reference uses 1 for a zero determinant, then tests the resulting
            // tangent. A zero determinant alone does not make the alternate policy unavailable.
            float factor=determinant==0?1:1/determinant;
            float tx=factor*(ev*ex-dv*fx),ty=factor*(ev*ey-dv*fy),tz=factor*(ev*ez-dv*fz);
            float inverse=inverseLength(tx,ty,tz);tx*=inverse;ty*=inverse;tz*=inverse;
            if(!isFinite(tx,ty,tz))return false;
            if(tx==0&&ty==0&&tz==0){zero=true;return false;}
            float ux=factor*(-eu*ex+du*fx),uy=factor*(-eu*ey+du*fy),uz=factor*(-eu*ez+du*fz);
            inverse=inverseLength(ux,uy,uz);ux*=inverse;uy*=inverse;uz*=inverse;
            if(!isFinite(ux,uy,uz))return false;
            // Retain the reference's tangent x normal orientation. Orthogonalizing against the
            // common quad normal would change the reference input on a nonplanar face.
            float cx=ty*normalZ-tz*normalY,cy=tz*normalX-tx*normalZ,cz=tx*normalY-ty*normalX;
            float orientation=ux*cx+uy*cy+uz*cz;
            if(!Float.isFinite(orientation))return false;
            tangentX=tx;tangentY=ty;tangentZ=tz;handedness=orientation<0?-1:1;
            return true;
        }
    }
    private static float inverseLength(float x,float y,float z){
        float squared=x*x+y*y+z*z;
        return squared==0?1:(float)(1.0/Math.sqrt(squared));
    }
    private static void finite(float x,float y){if(!isFinite(x,y))throw nonfinite();}
    private static void finite(float x,float y,float z){if(!isFinite(x,y,z))throw nonfinite();}
    private static void finite(float x,float y,float z,float w){if(!isFinite(x,y)||!isFinite(z,w))throw nonfinite();}
    private static void finite(float x,float y,float z,float u,float v){if(!isFinite(x,y,z)||!isFinite(u,v))throw nonfinite();}
    private static IllegalArgumentException nonfinite(){return new IllegalArgumentException("Nonfinite actual terrain vertex/attribute");}
    private static boolean isFinite(float x,float y){return Float.isFinite(x)&&Float.isFinite(y);}
    private static boolean isFinite(float x,float y,float z){return isFinite(x,y)&&Float.isFinite(z);}
}
